package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class MusicBrainzClient {

    // Miroir MusicBrainz configurable (Config.mbServer()) — était codé en dur sur musicbrainz.org
    // jusqu'ici malgré l'existence de la clé de config musicbrainz.server, jamais réellement lue.
    private static String mbBaseUrl() { return Config.get().mbServer(); }
    // 3 → 1 (2026-07-27) : avec l'intervalle de cadence MB (1,1s, incompressible — voir
    // MB_MIN_INTERVAL_MS, à ne jamais réduire sous peine de bannissement IP) et le timeout par
    // requête (HttpTimeouts.apiCall(), 20s par défaut), un appel qui échoue systématiquement coûtait
    // jusqu'à ~87s (20s + 1+20 + 2+20 + 4+20) avant d'abandonner — constaté en direct : MB répondait
    // lentement (129 timeouts/retry en quelques minutes), rendant la passe album-first (une requête
    // MB par dossier candidat) extrêmement lente sur une bibliothèque avec beaucoup de dossiers
    // compilation. 1 retry ramène le pire cas à ~41s tout en gardant une chance de récupérer un
    // accroc réseau ponctuel.
    private static final int    MAX_RETRIES = 1;

    private static final HttpClient http = HttpTimeouts.client();
    private final ObjectMapper mapper = new ObjectMapper();

    // Rate-limit MB centralisé ici — seul point de passage réel (getWithRetry, juste en dessous)
    // de TOUS les appels réseau MB de l'appli, y compris via des instances distinctes (le
    // MusicBrainzClient interne d'AcoustIdClient, une instance par tâche dans un pool de threads
    // type BatchProcessor/TaggingWorker...). Centraliser ici évite qu'un appelant oublie de
    // cadencer ses requêtes — remplace les rate-limits dispersés qui existaient avant côté
    // appelant (un sleep approximatif par fichier dans TaggingWorker, un appel manuel unique dans
    // BatchProcessor.findTags()), et cadence désormais chaque requête réseau réelle individuellement.
    private static final AtomicLong LAST_MB_REQUEST_MS = new AtomicLong(0);
    // Intervalle configurable (Config.mbRateLimitMs(), défaut 1100 = valeur d'origine) — NE JAMAIS
    // descendre en dessous sur la vraie API publique musicbrainz.org, risque de bannissement IP.
    // À réduire (voire 0) UNIQUEMENT si mbServer() pointe vers un miroir tiers avec sa propre
    // capacité (ex. musicbrainz.codeshy.com, même logique que sleepytime=0 dans le mb.py de
    // Headphones pour ce même miroir) — la responsabilité de ne changer les deux ensemble revient
    // à l'utilisateur, voir l'infobulle dans les Préférences.
    private static synchronized void mbRateLimit() {
        long minInterval = Config.get().mbRateLimitMs();
        if (minInterval <= 0) return;
        long now  = System.currentTimeMillis();
        long wait = minInterval - (now - LAST_MB_REQUEST_MS.get());
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        LAST_MB_REQUEST_MS.set(System.currentTimeMillis());
    }

    private String  lastRawJson      = "";
    /** Album préféré fourni par TaggingWorker pour orienter pickBestRelease(). */
    private String  preferredAlbum   = "";
    /** Code HTTP d'un échec DÉFINITIF (301/400/404…) sur le dernier getWithRetry(), 0 sinon —
     *  distingue "le serveur a répondu, mais avec une erreur qui ne se résoudra pas toute seule"
     *  d'un simple épuisement de tentatives 503/429 (transitoire, potentiellement bon au prochain
     *  essai) ou d'une IOException réseau. Voir lookupRecordingReleases()/CompilationClusterWorker
     *  pour l'usage : sans cette distinction, un recording dont le mirror MB renvoie 301 en boucle
     *  n'était jamais mis en cache (lastRawJson restait vide, aucun corps de réponse jamais capturé)
     *  et se re-questionnait indéfiniment à chaque passage de "Grouper par compilations" — 332
     *  requêtes gaspillées vers le même recording constatées en direct sur une seule session
     *  (2026-08-20), le correctif du 2026-08-15 (!raw.isBlank()) ne couvrant que le cas où UN corps
     *  de réponse a effectivement été reçu, jamais celui-ci où getWithRetry() abandonne avant.
     */
    private int     lastHttpErrorStatus = 0;

    /** Dernier JSON brut reçu — utilisé par TaggingWorker pour la mise en cache. */
    public String lastRawJson() { return lastRawJson; }
    /** Code HTTP d'un échec définitif (404 : parution supprimée ou fusionnée…) sur la dernière requête, 0 sinon. */
    public int lastHttpErrorStatus() { return lastHttpErrorStatus; }

    /**
     * Définit l'album préféré avant les appels de recherche — utilisé pour favoriser
     * la release MB dont le nom d'album correspond (ex. nom de dossier iTunes).
     * Passer "" pour désactiver l'indice.
     */
    public void setPreferredAlbum(String album) {
        this.preferredAlbum = album != null ? album.trim() : "";
    }

    /** Ce que le fichier en cours dit de lui-même (titre, artiste, durée, n° de piste…) : sert à CLASSER les résultats et à
     *  choisir la parution (voir {@link MatchScorer}). Une instance = un fichier (TaggingWorker) ; {@code NONE} = rien. */
    private MatchScorer.FileFacts fileFacts = MatchScorer.FileFacts.NONE;

    public void setFileFacts(MatchScorer.FileFacts facts) {
        this.fileFacts = facts == null ? MatchScorer.FileFacts.NONE : facts;
    }

    public MatchScorer.FileFacts fileFacts() { return fileFacts; }

    public String preferredAlbum() { return preferredAlbum; }

    /** Désérialise une réponse Recording Search MB déjà mise en cache (notes de pertinence MusicBrainz telles quelles). */
    public List<TagInfo> parseFromCache(String json) {
        return parseFromCache(json, "", "", false);
    }

    /** Pareil, en notant chaque résultat d'après sa ressemblance avec la requête {@code artist}/{@code title} qui l'a produit
     *  (voir {@link #parseRecordings}). */
    public List<TagInfo> parseFromCache(String json, String artist, String title) {
        return parseFromCache(json, artist, title, false);
    }

    /** {@code fuzzy} : la réponse vient de {@link #searchRecordingFuzzy} (l'artiste n'y était pas exigé tel quel). */
    public List<TagInfo> parseFromCache(String json, String artist, String title, boolean fuzzy) {
        try { return parseRecordings(mapper.readTree(json), artist, title, !fuzzy); }
        catch (Exception e) { return List.of(); }
    }

    /** Désérialise un Recording Lookup MB déjà mis en cache. */
    public TagInfo parseFromCacheLookup(String json) {
        try {
            JsonNode rec = mapper.readTree(json);
            TagInfo info = new TagInfo();
            info.score         = 100;
            info.title         = JsonText.of(rec.path("title"), "").trim();
            info.comment       = JsonText.of(rec.path("disambiguation"), "").trim();
            info.recordingMbid = JsonText.of(rec.path("id"), "").trim();
            extractTrackArtists(rec.path("artist-credit"), info);
            JsonNode isrcsCached = rec.path("isrcs");
            if (isrcsCached.isArray() && !isrcsCached.isEmpty()) info.isrc = JsonText.of(isrcsCached.get(0), "").trim();
            int lengthMsCached = rec.path("length").asInt(0);
            if (lengthMsCached > 0) info.mbDurationSec = lengthMsCached / 1000;
            boolean onlyOfficial = Config.get().bool("musicbrainz.only_official", true);
            JsonNode chosen = findBestRelease(rec.path("releases"), onlyOfficial);
            if (chosen == null) chosen = findBestRelease(rec.path("releases"), false);
            if (chosen != null) {
                info.releaseMbid      = JsonText.of(chosen.path("id"), "").trim();
                info.album            = JsonText.of(chosen.path("title"), "").trim();
                info.releaseGroupMbid = JsonText.of(chosen.path("release-group").path("id"), "").trim();
                String date = JsonText.of(chosen.path("date"), "");
                info.year = date.length() >= 4 ? date.substring(0, 4) : date;
                info.date = fullDate(date);
                JsonNode rc = chosen.path("artist-credit");
                if (rc.isArray() && !rc.isEmpty()) {
                    info.albumArtist     = JsonText.of(rc.get(0).path("name"), "").trim();
                    info.albumArtistSort = JsonText.of(rc.get(0).path("artist").path("sort-name"), "").trim();
                }
                if (info.albumArtist.isBlank())     info.albumArtist     = info.artist;
                if (info.albumArtistSort.isBlank()) info.albumArtistSort = info.artistSort;
                info.language = JsonText.of(chosen.path("text-representation").path("language"), "").trim();
                extractSecondaryTypes(chosen, info);
                extractReleaseDetails(chosen, info);
                extractMediaInfo(chosen, info);
            }
            return info;
        } catch (Exception e) { return null; }
    }

    public List<TagInfo> searchRecording(String artist, String title) throws Exception {
        String query = buildQuery(artist, title);
        if (query.isBlank()) return List.of();

        String url = mbBaseUrl() + "/recording?query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&fmt=json&limit=" + Config.get().num("musicbrainz.results_limit", 5)
                + "&inc=releases+release-groups+artist-credits+isrcs+artist-rels+work-rels+labels";

        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();

        lastRawJson = response.body();
        return parseRecordings(mapper.readTree(lastRawJson), artist, title, true);
    }

    /** Surcharge avec album pour les fichiers sans artiste mais avec release connue. */
    public List<TagInfo> searchRecording(String artist, String title, String album) throws Exception {
        String query = buildQuery(artist, title, album);
        if (query.isBlank()) return List.of();

        String url = mbBaseUrl() + "/recording?query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&fmt=json&limit=" + Config.get().num("musicbrainz.results_limit", 5)
                + "&inc=releases+release-groups+artist-credits+isrcs+artist-rels+work-rels+labels";

        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();

        lastRawJson = response.body();
        return parseRecordings(mapper.readTree(lastRawJson), artist, title, true);
    }

    /**
     * Recherche TOLÉRANTE (2026-12-05, comparaison avec Picard et SongKong) : la recherche habituelle exige l'expression exacte
     * du titre ET de l'artiste, donc une faute de frappe, un mot en plus ou en moins (« Sweet Child O Mine » / « Sweet Child
     * o’ Mine », « Champagne Supernoova ») ne donne rien. Ici chaque mot peut différer d'une lettre, au moins un mot du titre
     * et un mot de l'artiste doivent se retrouver, et la durée du fichier (champ {@code qdur} de MusicBrainz, en tranches de
     * 2 s) fait remonter la version de la bonne longueur. Les résultats sont ensuite notés par leur VRAIE ressemblance avec
     * la requête (voir {@link #parseRecordings}), jamais par la pertinence de la recherche : un résultat trop différent
     * reste sous le seuil. Vérifié en direct : « oassis / champagne supernoova » → Oasis, Champagne Supernova (bonne durée
     * en tête).
     */
    public List<TagInfo> searchRecordingFuzzy(String artist, String title, int durationSec) throws Exception {
        String query = buildFuzzyQuery(artist, title, durationSec);
        if (query.isBlank()) return List.of();
        String url = mbBaseUrl() + "/recording?query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&fmt=json&limit=" + Math.max(10, Config.get().num("musicbrainz.results_limit", 5))
                + "&inc=releases+release-groups+artist-credits+isrcs+artist-rels+work-rels+labels";
        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();
        lastRawJson = response.body();
        return parseRecordings(mapper.readTree(lastRawJson), artist, title, false);
    }

    /** {@code +recording:(mot~1 …) +artist:(mot~1 …) qdur:N} — mots de 4 lettres et plus tolérés à une lettre près ; vide si
     *  le titre ou l'artiste manque (une recherche tolérante sur un seul champ ramènerait n'importe quoi). */
    static String buildFuzzyQuery(String artist, String title, int durationSec) {
        String t = fuzzyTerms(title), a = fuzzyTerms(artist);
        if (t.isEmpty() || a.isEmpty()) return "";
        String q = "+recording:(" + t + ") +artist:(" + a + ")";
        if (durationSec > 0) q += " qdur:" + (durationSec / 2);
        return q;
    }

    private static String fuzzyTerms(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(java.util.Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String w : n.split("[^\\p{L}\\p{N}]+")) {
            if (w.isEmpty()) continue;
            if (w.equals("and") || w.equals("or") || w.equals("not")) continue;   // opérateurs Lucene
            out.add(w.length() >= 4 ? w + "~1" : w);
            if (out.size() >= 10) break;
        }
        return String.join(" ", out);
    }

    private String buildQuery(String artist, String title) {
        return buildQuery(artist, title, "");
    }

    private String buildQuery(String artist, String title, String album) {
        List<String> parts = new ArrayList<>();
        if (!title.isBlank())  parts.add("recording:\"" + escapeLucene(title)  + "\"");
        if (!artist.isBlank()) parts.add("artist:\""    + escapeLucene(artist) + "\"");
        if (!album.isBlank())  parts.add("release:\""   + escapeLucene(album)  + "\"");
        if (parts.isEmpty()) return "";
        // Durée du fichier en terme FACULTATIF (2026-12-05, comme Picard) : mêmes résultats, mais la version de la bonne
        // durée passe en tête. Vérifié en direct : « Oasis / Wonderwall » sans durée → lives de 222 à 302 s en tête (la
        // version studio n'était même pas dans les 5 premiers) ; avec qdur → la version de 258 s en tête.
        String q = String.join(" AND ", parts);
        if (fileFacts.durationSec() > 0) q += " qdur:" + (fileFacts.durationSec() / 2);
        return q;
    }

    /** Échappe les caractères spéciaux Lucene (requis par l'API MB). */
    private static String escapeLucene(String s) {
        return s.replace("\\", "\\\\")
                .replace("+",  "\\+")
                .replace("-",  "\\-")
                .replace("&&", "\\&&")
                .replace("||", "\\||")
                .replace("!",  "\\!")
                .replace("(",  "\\(")
                .replace(")",  "\\)")
                .replace("{",  "\\{")
                .replace("}",  "\\}")
                .replace("[",  "\\[")
                .replace("]",  "\\]")
                .replace("^",  "\\^")
                .replace("~",  "\\~")
                .replace("*",  "\\*")
                .replace("?",  "\\?")
                .replace(":",  "\\:")
                .replace("/",  "\\/")
                // Un guillemet dans la valeur était jusqu'ici SUPPRIMÉ plutôt qu'échappé — les
                // champs de la requête sont eux-mêmes entre guillemets (recording:"..."), donc un
                // titre/artiste contenant un guillemet littéral (ex. une référence "12"" vinyle,
                // ou un nom scrappé avec des guillemets anglais courbes normalisés en droits) était
                // silencieusement altéré au lieu d'être recherché tel quel — \" est la séquence
                // Lucene standard pour un guillemet littéral à l'intérieur d'une phrase.
                .replace("\"", "\\\"");
    }

    /**
     * GET avec retry exponentiel sur 503/429 (MB rate-limit ou surcharge).
     * Comme Picard ratecontrol.py : backoff jusqu'à ~30 secondes.
     */
    // ── Compteur de requêtes réelles par type (diagnostic : où part le quota de 1 requête / 1,1 s ?) ─────────
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> REQUEST_STATS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Type de requête déduit de l'URL : « recherche recording », « lookup release »… (sans identifiants). */
    static String requestKind(String url) {
        String path = url.replaceFirst("^https?://[^/]+(/[^/]+)?/ws/2/?", "").replaceFirst("^.*?/ws/2/?", "");
        int q = path.indexOf('?');
        String head = q >= 0 ? path.substring(0, q) : path;
        String type = head.contains("/") ? head.substring(0, head.indexOf('/')) : head;
        boolean lookup = head.contains("/");
        return type.isEmpty() ? "autre" : (lookup ? "lookup " : "recherche ") + type;
    }

    /** Nombre de requêtes MusicBrainz réellement envoyées depuis le dernier {@link #resetRequestStats()}. */
    public static java.util.Map<String, Long> requestStats() {
        java.util.Map<String, Long> m = new java.util.TreeMap<>();
        REQUEST_STATS.forEach((k, v) -> m.put(k, v.sum()));
        return m;
    }

    public static void resetRequestStats() { REQUEST_STATS.clear(); URL_STATS.clear(); }

    // URL exactes → nombre de fois demandées : repère les requêtes IDENTIQUES refaites (donc mettables en cache).
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> URL_STATS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static java.util.Map<String, Long> requestUrlStats() {
        java.util.Map<String, Long> m = new java.util.HashMap<>();
        URL_STATS.forEach((k, v) -> m.put(k, v.sum()));
        return m;
    }

    // ── Cache de session des lookups (release / recording) ───────────────────────────────────────────────────
    // Un lookup release est demandé une fois PAR PISTE d'un même album (fillTrackPositionFromRelease) : 12 pistes = 12
    // fois la même requête de 1,1 s de quota. Le corps est donc partagé entre toutes les instances et tous les outils
    // (identification, complétion d'album, compilations…) pendant 60 min, et les demandes SIMULTANÉES de la même URL
    // n'en font qu'une (le thread suivant attend la réponse du premier).
    private static final long BODY_TTL_MS = 60L * 60 * 1000;
    private static final java.util.LinkedHashMap<String, Object[]> BODY_LRU =
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Object[]> e) { return size() > 400; }
            };
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>> BODY_INFLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Corps JSON de {@code url} (200 seulement), depuis le cache de session si présent ; {@code null} en cas d'échec. */
    private String getBodyCached(String url) throws Exception {
        if (!Config.get().bool("musicbrainz.session_cache", true)) {   // réglage de secours / comparaisons de mesure
            HttpResponse<String> direct = getWithRetry(url);
            return direct == null ? null : direct.body();
        }
        synchronized (BODY_LRU) {
            Object[] hit = BODY_LRU.get(url);
            if (hit != null && System.currentTimeMillis() - (Long) hit[1] < BODY_TTL_MS) return (String) hit[0];
        }
        java.util.concurrent.CompletableFuture<String> mine = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<String> other = BODY_INFLIGHT.putIfAbsent(url, mine);
        if (other != null) {
            try { return other.get(); }                       // un autre thread charge déjà cette URL
            catch (java.util.concurrent.ExecutionException ee) { return null; }
        }
        try {
            HttpResponse<String> r = getWithRetry(url);
            String body = r == null ? null : r.body();
            if (body != null) synchronized (BODY_LRU) { BODY_LRU.put(url, new Object[]{ body, System.currentTimeMillis() }); }
            mine.complete(body);
            return body;
        } catch (Exception ex) {
            mine.completeExceptionally(ex);
            throw ex;
        } finally {
            BODY_INFLIGHT.remove(url, mine);
        }
    }
    private HttpResponse<String> getWithRetry(String url) throws Exception {
        REQUEST_STATS.computeIfAbsent(requestKind(url), k -> new java.util.concurrent.atomic.LongAdder()).increment();
        URL_STATS.computeIfAbsent(url, k -> new java.util.concurrent.atomic.LongAdder()).increment();
        lastHttpErrorStatus = 0;
        int delayMs = 1000;
        int redirects = 0;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            if (attempt > 0) {
                System.out.println("  MB retry " + attempt + "/" + MAX_RETRIES + " dans " + (delayMs / 1000) + "s...");
                Thread.sleep(delayMs);
                delayMs = Math.min(delayMs * 2, 30_000);
            }
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", Config.get().userAgent())
                    .timeout(HttpTimeouts.apiCall())
                    .GET();
            // Authentification HTTP Basic optionnelle — miroir tiers type musicbrainz.codeshy.com
            // (Headphones Indexer VIP), voir Config.mbAuthUser()/mbAuthPass(). Vide par défaut =
            // aucun header, comportement identique à avant sur l'API publique.
            String authUser = Config.get().mbAuthUser();
            String authPass = Config.get().mbAuthPass();
            if (!authUser.isBlank() && !authPass.isBlank()) {
                String basic = java.util.Base64.getEncoder().encodeToString(
                        (authUser + ":" + authPass).getBytes(StandardCharsets.UTF_8));
                reqBuilder.header("Authorization", "Basic " + basic);
            }
            HttpRequest request = reqBuilder.build();
            mbRateLimit();
            HttpResponse<String> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (java.io.IOException ioe) {
                // Échec au niveau connexion/TLS (ex. "Remote host terminated the handshake") — pas
                // une réponse HTTP, donc jamais couvert par le contrôle status==503/429 ci-dessous ;
                // sans ce catch, un simple accroc réseau transitoire (constaté en direct : la même
                // requête réussit parfois quelques secondes plus tard) faisait échouer la recherche
                // MB définitivement dès le premier essai, sans jamais utiliser le backoff déjà prévu
                // ici pour 503/429. InterruptedException volontairement PAS attrapée ici : une
                // annulation utilisateur en cours de requête ne doit jamais déclencher de retry.
                System.out.println("  MB " + ioe.getClass().getSimpleName() + " (retry) : " + ioe.getMessage());
                continue;
            }
            int status = response.statusCode();
            if (status == 200) return response;
            if (status == 503 || status == 429) continue; // retry
            // MBID fusionné : MusicBrainz renvoie un 301 vers le nouvel identifiant. Le miroir (codeshy) l'envoie vers une
            // adresse en http://, que le client HTTP refuse de suivre depuis https — la recherche finissait en « MB HTTP 301 »
            // (vu le 2026-12-06 : réparation de la casse, compléments, MBID déjà dans les tags). Suivi ici, en https, sur le
            // même serveur seulement (l'en-tête d'authentification du miroir ne part jamais ailleurs).
            if (status >= 301 && status <= 308 && redirects < 3) {
                String next = sameHostRedirect(url, response.headers().firstValue("Location").orElse(null));
                if (next != null) {
                    url = next;
                    redirects++;
                    attempt--;
                    continue;
                }
            }
            System.out.println("  MB HTTP " + status + " : " + url);
            lastHttpErrorStatus = status; // erreur définitive (voir son commentaire de champ)
            return null;
        }
        System.out.println("  MB : échec après " + MAX_RETRIES + " tentatives");
        return null;
    }

    /** Adresse à suivre pour une redirection de MusicBrainz, avec le protocole de la requête (https reste https), ou null
     *  si elle mène vers un autre serveur ou un autre port. */
    static String sameHostRedirect(String from, String location) {
        if (location == null || location.isBlank()) return null;
        try {
            URI base = URI.create(from);
            URI to = base.resolve(location.trim());
            String scheme = to.getScheme();
            if (to.getHost() == null || !to.getHost().equalsIgnoreCase(base.getHost())) return null;
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
            if (to.getPort() != base.getPort()) return null;
            String next = base.getScheme() + to.toString().substring(scheme.length());
            return next.equals(from) ? null : next;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Résultats d'une recherche d'enregistrements.
     *
     * <p>Note (2026-12-05) : jusqu'ici {@code score} était la pertinence de la recherche MusicBrainz, ramenée à 100 pour le
     * premier résultat quel qu'il soit — « Angel of Harlem » pour la requête « U2 / Angel » sortait à 100, et le seuil
     * d'acceptation (90) ne filtrait presque rien. Quand la requête est connue, la note est maintenant la RESSEMBLANCE du
     * résultat avec elle (titre principal et artiste principal, voir {@link MatchScorer#identity}) ; sans artiste dans la
     * requête, elle ne peut que baisser la note MusicBrainz, jamais l'augmenter.
     *
     * <p>{@code artistRequired} : la recherche EXACTE exige déjà l'artiste tel quel (nom crédité compris : « P!nk » trouvé
     * par « Pink », un nom non latin trouvé par sa forme créditée) — l'artiste y compte donc pour acquis, seul le titre est
     * jugé. La recherche tolérante, elle, n'exige qu'un mot approchant : l'artiste y est jugé aussi.
     *
     * <p>Ordre : la note d'abord (le seuil d'acceptation et la boucle de durée de TaggingWorker comptent dessus), puis, à
     * note égale, la ressemblance avec le FICHIER (titre complet, durée, album, n° de piste…) : parmi plusieurs versions d'un
     * même morceau, celle de la bonne durée passe devant.
     */
    private List<TagInfo> parseRecordings(JsonNode root, String queryArtist, String queryTitle, boolean artistRequired) {
        List<TagInfo> results = new ArrayList<>();
        List<Double> fits = new ArrayList<>();
        boolean onlyOfficial = Config.get().bool("musicbrainz.only_official", true);
        MatchScorer.Prefs prefs = MatchScorer.Prefs.fromConfig();
        boolean rescore = queryTitle != null && !queryTitle.isBlank();
        boolean artistKnown = queryArtist != null && !queryArtist.isBlank();

        for (JsonNode rec : root.path("recordings")) {
            TagInfo info = new TagInfo();
            info.score         = rec.path("score").asInt();
            info.title         = JsonText.of(rec.path("title"), "").trim();
            info.comment       = JsonText.of(rec.path("disambiguation"), "").trim();
            info.recordingMbid = JsonText.of(rec.path("id"), "").trim();
            JsonNode isrcsNode = rec.path("isrcs");
            if (isrcsNode.isArray() && !isrcsNode.isEmpty()) info.isrc = JsonText.of(isrcsNode.get(0), "").trim();
            // Durée déclarée par MB pour CET enregistrement (ms) — voir TagInfo.mbDurationSec et
            // TaggingWorker.isDurationMismatch() pour la détection de rip tronqué/mauvais match.
            int lengthMs = rec.path("length").asInt(0);
            if (lengthMs > 0) info.mbDurationSec = lengthMs / 1000;

            // ── Artiste(s) piste ───────────────────────────────────────────
            extractTrackArtists(rec.path("artist-credit"), info);

            // ── Release choisie ────────────────────────────────────────────
            JsonNode releases = rec.path("releases");
            JsonNode chosen   = findBestRelease(releases, onlyOfficial);
            if (chosen == null) chosen = findBestRelease(releases, false);
            if (chosen != null) {
                info.releaseMbid      = JsonText.of(chosen.path("id"), "").trim();
                info.album            = JsonText.of(chosen.path("title"), "").trim();
                info.releaseGroupMbid = JsonText.of(chosen.path("release-group").path("id"), "").trim();

                // Année (MB peut renvoyer "2003-05-01" → on tronque à 4)
                String date = JsonText.of(chosen.path("date"), "");
                info.year = date.length() >= 4 ? date.substring(0, 4) : date;
                info.date = fullDate(date);

                // AlbumArtist — présent dans la release si inc=artist-credits
                JsonNode releaseCredits = chosen.path("artist-credit");
                if (releaseCredits.isArray() && !releaseCredits.isEmpty()) {
                    JsonNode rac = releaseCredits.get(0);
                    info.albumArtist     = JsonText.of(rac.path("name"), "").trim();
                    info.albumArtistSort = JsonText.of(rac.path("artist").path("sort-name"), "").trim();
                }
                if (info.albumArtist.isBlank()) info.albumArtist = info.artist;
                if (info.albumArtistSort.isBlank()) info.albumArtistSort = info.artistSort;

                // Release-group secondary types (Compilation, Live, Soundtrack, Greatest Hits)
                extractSecondaryTypes(chosen, info);
                extractReleaseDetails(chosen, info);

                // Media — piste, disc, totaux
                extractMediaInfo(chosen, info);
            }

            // Année de première sortie (disponible dans les résultats de recherche)
            String frd = JsonText.of(rec.path("first-release-date"), "").trim();
            if (frd.length() >= 4 && info.originalYear.isBlank())
                info.originalYear = frd.substring(0, 4);
            if (info.originalDate.isBlank()) info.originalDate = fullDate(frd);

            // Relations (compositeur, producteur, parolier…) si inclus dans la réponse
            extractRelations(rec.path("relations"), info);

            if (rescore) {
                double like = artistKnown && artistRequired
                        ? MatchScorer.identityArtistGiven(queryTitle, info.title)
                        : MatchScorer.identity(queryTitle, queryArtist, info.title, info.artist);
                int likeness = (int) Math.round(100 * like);
                info.score = artistKnown ? likeness : Math.min(info.score, likeness);
            }
            fits.add(MatchScorer.pairFit(fileFacts, info.title, info.artist, info.mbDurationSec, preferredAlbum,
                    chosen == null ? null : MatchScorer.fromMbRelease(chosen), prefs));
            results.add(info);
        }
        Integer[] order = new Integer[results.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (x, y) -> {      // tri stable : l'ordre MusicBrainz départage le reste
            int c = Integer.compare(results.get(y).score, results.get(x).score);
            return c != 0 ? c : Double.compare(fits.get(y), fits.get(x));
        });
        List<TagInfo> sorted = new ArrayList<>(results.size());
        for (Integer i : order) sorted.add(results.get(i));
        return sorted;
    }

    private void extractSecondaryTypes(JsonNode release, TagInfo info) {
        JsonNode secTypes = release.path("release-group").path("secondary-types");
        // Type de parution COMPLET façon Picard (releasetype multi-valeur) : primaire d'abord, puis
        // chaque type secondaire, en minuscules (convention des tags MusicBrainz : "album", "live",
        // "compilation", "dj-mix"...), séparés par ";" — ex. "album;live". Avant le 2026-09-20 seul le
        // type primaire ("Album") était écrit, les secondaires n'alimentaient que les drapeaux
        // isLive/isCompilation... sans jamais apparaître dans le tag "MusicBrainz Album Type".
        java.util.List<String> types = new java.util.ArrayList<>();
        String ptype = JsonText.of(release.path("release-group").path("primary-type"), "").trim();
        if (!ptype.isBlank()) types.add(ptype.toLowerCase(java.util.Locale.ROOT));
        if (secTypes.isArray()) {
            for (JsonNode t : secTypes) {
                String type = t.asText();
                if ("Compilation".equalsIgnoreCase(type))    info.isCompilation  = "1";
                if ("Live".equalsIgnoreCase(type))            info.isLive         = "1";
                if ("Soundtrack".equalsIgnoreCase(type))      info.isSoundtrack   = "1";
                if ("Greatest Hits".equalsIgnoreCase(type))   info.isGreatestHits = "1";
                String low = type.trim().toLowerCase(java.util.Locale.ROOT);
                if (!low.isBlank() && !types.contains(low)) types.add(low);
            }
        }
        if (Config.get().vaName().equalsIgnoreCase(info.albumArtist) || "Various Artists".equalsIgnoreCase(info.albumArtist)) info.isCompilation = "1";

        if (!types.isEmpty()) info.releaseType = String.join(";", types);
    }

    /** Date MusicBrainz telle quelle si c'est bien "AAAA", "AAAA-MM" ou "AAAA-MM-JJ", sinon "" —
     *  garde year/originalYear (4 chiffres) inchangés, ne sert qu'aux champs date/originalDate. */
    private static String fullDate(String raw) {
        String s = raw == null ? "" : raw.trim();
        return TagInfo.isIsoDate(s) ? s : "";
    }

    /**
     * Extrait tous les artistes d'un nœud artist-credit MB.
     * Remplit info.artist/artistSort/artistMbid (premier artiste) ET
     * info.artists/artistsSort (tous, séparés par \0).
     */
    private void extractTrackArtists(JsonNode credits, TagInfo info) {
        if (!credits.isArray() || credits.isEmpty()) return;
        boolean standardize = Config.get().standardizeArtists();
        StringBuilder fullName = new StringBuilder(); // nom complet avec joinphrase ("Simon & Garfunkel")
        StringBuilder names    = new StringBuilder(); // noms \0-séparés pour TXXX:ARTISTS
        StringBuilder sorts    = new StringBuilder();
        for (int i = 0; i < credits.size(); i++) {
            JsonNode ac    = credits.get(i);
            // credit name = tel qu'imprimé sur le disque, standard name = nom MB officiel
            String creditName  = JsonText.of(ac.path("name"), "").trim();
            String standardName= JsonText.of(ac.path("artist").path("name"), "").trim();
            String name = (standardize && !standardName.isBlank()) ? standardName : creditName;
            String sort   = JsonText.of(ac.path("artist").path("sort-name"), "").trim();
            String join   = JsonText.of(ac.path("joinphrase"), ""); // ex: " & ", " feat. "
            fullName.append(name).append(join);
            if (i == 0) {
                info.artistSort = sort;
                info.artistMbid = JsonText.of(ac.path("artist").path("id"), "").trim();
            }
            if (!name.isBlank()) { if (names.length() > 0) names.append('\0'); names.append(name); }
            if (!sort.isBlank()) { if (sorts.length() > 0) sorts.append('\0'); sorts.append(sort); }
        }
        info.artist      = fullName.toString().trim();
        info.artists     = names.toString();
        info.artistsSort = sorts.toString();
    }

    /**
     * Extrait script, country, barcode, statut, label/catalogue et l'id MusicBrainz de l'artiste
     * de la parution depuis la release (disponibles en inline recording lookup). Avant ce
     * correctif, seuls script/country étaient lus — barcode/label/catalogNo/releaseStatus/
     * albumArtistMbid existaient déjà (barcode/catalogNo) ou ont été ajoutés au modèle
     * (label/releaseStatus/albumArtistMbid) mais restaient systématiquement vides : comparé à
     * Picard sur le même fichier, ces champs étaient présents côté MusicBrainz mais jamais lus ici.
     */
    private void extractReleaseDetails(JsonNode release, TagInfo info) {
        String sc = JsonText.of(release.path("text-representation").path("script"), "").trim();
        if (!sc.isBlank() && info.script.isBlank()) info.script = sc;

        // Langue de la parution — jusqu'ici lue UNIQUEMENT dans le chemin lookupRecording ; le chemin
        // recherche texte et les tracklists (TOC/groupe/complétion d'album) la laissaient vide.
        String lang = JsonText.of(release.path("text-representation").path("language"), "").trim();
        if (!lang.isBlank() && info.language.isBlank()) info.language = lang;

        String co = JsonText.of(release.path("country"), "").trim();
        if (!co.isBlank() && info.country.isBlank()) info.country = co;

        String bc = JsonText.of(release.path("barcode"), "").trim();
        if (!bc.isBlank() && info.barcode.isBlank()) info.barcode = bc;

        String status = JsonText.of(release.path("status"), "").trim();
        if (!status.isBlank() && info.releaseStatus.isBlank()) info.releaseStatus = status;

        // ASIN — champ de premier niveau, TOUJOURS présent dans la réponse si MB le connaît, sans
        // inc= particulier (vérifié en direct, ex. Thriller de Michael Jackson : "asin":"B00002663R")
        // — jamais lu jusqu'ici malgré ce même appel /release déjà fait pour barcode/statut/label
        // juste au-dessus (2026-09-13, trouvé par audit).
        String asin = JsonText.of(release.path("asin"), "").trim();
        if (!asin.isBlank() && info.amazonId.isBlank()) info.amazonId = asin;

        // URLs officiel/Wikipedia de la PARUTION — présent seulement si inc=url-rels a été demandé.
        // "wikidata" (pas littéralement "wikipedia" — MB ne lie jamais directement un release à un
        // article Wikipedia, seulement à sa fiche Wikidata, qui elle-même pointe vers Wikipedia)
        // est le type de relation réellement utilisé, vérifié en direct (Dark Side of the Moon).
        // "official homepage" existe aussi comme type MB valide pour une release, absent de cet
        // exemple précis mais présent sur d'autres — les deux jamais lus jusqu'ici (2026-09-13,
        // trouvé par audit).
        JsonNode relUrls = release.path("relations");
        if (relUrls.isArray()) {
            for (JsonNode r : relUrls) {
                String type = JsonText.of(r.path("type"), "");
                String url  = JsonText.of(r.path("url").path("resource"), "").trim();
                if (url.isBlank()) continue;
                if ("license".equals(type) && info.license.isBlank())
                    info.license = url;
                else if ("official homepage".equals(type) && info.releaseOfficialUrl.isBlank())
                    info.releaseOfficialUrl = url;
                else if ("wikidata".equals(type) && info.releaseWikipediaUrl.isBlank())
                    info.releaseWikipediaUrl = url;
            }
        }

        // label-info : présent seulement si inc=labels a été demandé — un release peut avoir
        // plusieurs labels (co-productions), on garde le premier comme le fait Picard.
        JsonNode labelInfo = release.path("label-info");
        if (labelInfo.isArray() && !labelInfo.isEmpty()) {
            JsonNode first = labelInfo.get(0);
            String labelName = JsonText.of(first.path("label").path("name"), "").trim();
            String catNo     = JsonText.of(first.path("catalog-number"), "").trim();
            if (!labelName.isBlank() && info.label.isBlank())    info.label    = labelName;
            if (!catNo.isBlank()     && info.catalogNo.isBlank()) info.catalogNo = catNo;
        }

        // Id de l'artiste de la PARUTION — distinct de artistMbid (artiste de la PISTE, déjà
        // rempli par extractTrackArtists). Même nœud artist-credit que celui lu par les deux
        // appelants pour albumArtist/albumArtistSort, relu ici pour rester dans cette seule
        // méthode partagée plutôt que dupliquer l'extraction dans les deux call sites.
        JsonNode releaseCredits = release.path("artist-credit");
        if (releaseCredits.isArray() && !releaseCredits.isEmpty() && info.albumArtistMbid.isBlank()) {
            String raid = JsonText.of(releaseCredits.get(0).path("artist").path("id"), "").trim();
            if (!raid.isBlank()) info.albumArtistMbid = raid;
        }
    }

    /**
     * Parution retenue pour un enregistrement, parmi celles que MusicBrainz renvoie avec lui. Filtres de l'utilisateur
     * d'abord (officielles seulement, types admis/exclus), puis une note {@link MatchScorer#releaseChoice} : nom d'album
     * annoncé par les tags ou le dossier, statut officiel, préférences pays/support/type, et — nouveau le 2026-12-05 — ce
     * que dit le FICHIER : nombre de pistes du disque, numéro de piste, année. Avant, à nom d'album égal, une compilation de
     * 40 titres pouvait l'emporter sur l'album de 12 pistes d'où vient le fichier (piste 3/12, 1995) par le seul ordre de la
     * réponse. À égalité, la date départage ({@link #preferByYear}).
     */
    private JsonNode findBestRelease(JsonNode releases, boolean onlyOfficial) {
        if (!releases.isArray() || releases.isEmpty()) return null;

        String[]  allowedPrimary      = Config.get().allowedPrimaryTypes();
        String[]  excludedSecondary   = Config.get().excludedSecondaryTypes();
        MatchScorer.Prefs prefs       = MatchScorer.Prefs.fromConfig();

        JsonNode best      = null;
        double   bestScore = Double.NEGATIVE_INFINITY;

        for (JsonNode r : releases) {
            String status  = JsonText.of(r.path("status"), "");
            if (onlyOfficial && !"Official".equalsIgnoreCase(status)) continue;

            // Filtre type primaire (Album, Single, EP, Broadcast, Other)
            if (allowedPrimary.length > 0) {
                String ptype = JsonText.of(r.path("release-group").path("primary-type"), "").trim();
                boolean ok = false;
                for (String t : allowedPrimary) if (t.trim().equalsIgnoreCase(ptype)) { ok = true; break; }
                if (!ok) continue;
            }

            // Filtre types secondaires exclus (Compilation, Live, Soundtrack, etc.)
            if (excludedSecondary.length > 0) {
                JsonNode secTypes = r.path("release-group").path("secondary-types");
                boolean excluded = false;
                if (secTypes.isArray()) {
                    outer:
                    for (JsonNode st : secTypes) {
                        String stName = st.asText();
                        for (String ex : excludedSecondary)
                            if (ex.trim().equalsIgnoreCase(stName)) { excluded = true; break outer; }
                    }
                }
                if (excluded) continue;
            }

            double score = MatchScorer.releaseChoice(fileFacts, preferredAlbum, MatchScorer.fromMbRelease(r), prefs);

            if (best == null || score > bestScore + 1e-9) {
                bestScore = score; best = r;
            } else if (Math.abs(score - bestScore) <= 1e-9) {
                // Départage par date à égalité stricte de score — écart trouvé vs OneTagger
                // (crates/onetagger-tagger/src/lib.rs: sort_tracks, MultipleMatchesSort::
                // {Oldest,Newest}, analyse du code source cloné 2026-09-18) : sans ce tie-break,
                // seul l'ordre de retour de l'API MusicBrainz départageait deux releases par
                // ailleurs identiques pour ce score — pas une vraie politique délibérée. Réutilise
                // musicbrainz.preferred_year, une clé de réglage déjà présente dans
                // settings.properties ("original") mais jamais lue nulle part avant ce correctif —
                // "original" = préférer la date la PLUS ANCIENNE (probable édition d'origine,
                // convention habituelle de taguage), toute autre valeur = la plus récente.
                best = preferByYear(best, r);
            }
        }
        if (best != null) return best;
        // Repli sur releases.get(0) SEULEMENT si rien n'a été explicitement exclu par l'utilisateur
        // (2026-09-19, audit dédié "garde-fous qui ne bloquent en réalité rien") : avant ce
        // correctif, si allowedPrimary/excludedSecondary rejetaient TOUTES les releases (seul
        // onlyOfficial était pris en compte ici), le code retombait quand même sur la toute première
        // release renvoyée par MusicBrainz — potentiellement EXACTEMENT le type que l'utilisateur a
        // demandé d'exclure (ex. "Compilation"/"Live" dans releases.excluded_secondary_types), si cet
        // enregistrement n'existe QUE sous ce type chez MB. Inactif chez cet utilisateur pour
        // l'instant (ces deux réglages sont vides dans settings.properties), mais un piège réel dès
        // qu'ils seraient renseignés.
        if (onlyOfficial || allowedPrimary.length > 0 || excludedSecondary.length > 0) return null;
        return releases.get(0);
    }

    private JsonNode preferByYear(JsonNode a, JsonNode b) {
        String dateA = JsonText.of(a.path("date"), "");
        String dateB = JsonText.of(b.path("date"), "");
        if (dateA.isBlank()) return dateB.isBlank() ? a : b;
        if (dateB.isBlank()) return a;
        boolean preferOldest = "original".equalsIgnoreCase(Config.get().str("musicbrainz.preferred_year", "original"));
        int cmp = dateA.compareTo(dateB); // format ISO (YYYY ou YYYY-MM-DD) : comparable en texte
        return preferOldest ? (cmp <= 0 ? a : b) : (cmp >= 0 ? a : b);
    }

    private void extractMediaInfo(JsonNode release, TagInfo info) {
        JsonNode media = release.path("media");
        if (!media.isArray() || media.isEmpty()) return;

        // discTotal = nombre de médias (disques). Une RECHERCHE ne renvoie que le disque qui contient le morceau : le nombre
        // total de disques y est dans « count » (vérifié en direct le 2026-12-05 : « Stop the Clocks », count=3, seul le
        // disque 3 listé) — sans lui, le n° de disque d'une parution multi-disques trouvée par recherche n'était jamais écrit.
        int discCount = Math.max(media.size(), release.path("count").asInt(0));
        if (discCount > 1) info.discTotal = String.valueOf(discCount);

        // Trouver le média qui contient la piste cherchée (« track » dans une recherche, « tracks » dans un lookup inc=media)
        for (JsonNode medium : media) {
            JsonNode tracks = medium.path("track");
            if (!tracks.isArray() || tracks.isEmpty()) tracks = medium.path("tracks");
            if (tracks.isArray() && !tracks.isEmpty()) {
                // trackTotal du medium courant
                int tc = medium.path("track-count").asInt(0);
                if (tc > 0) info.trackTotal = String.valueOf(tc);

                // Numéro de piste
                JsonNode t = tracks.get(0);
                info.track = JsonText.of(t.path("number"), "").trim();
                // "MusicBrainz Release Track Id" (id de la piste dans CETTE parution) et titre du disque —
                // deux tags que Picard écrit et qu'OpenTagger n'écrivait jamais (2026-09-20).
                String rtid = JsonText.of(t.path("id"), "").trim();
                if (!rtid.isBlank() && info.releaseTrackMbid.isBlank()) info.releaseTrackMbid = rtid;
                String dtitle = JsonText.of(medium.path("title"), "").trim();
                if (!dtitle.isBlank() && info.discSubtitle.isBlank()) info.discSubtitle = dtitle;

                // Numéro de disc (position du medium)
                int pos = medium.path("position").asInt(0);
                if (pos > 0 && discCount > 1) info.discNo = String.valueOf(pos);

                // Support (CD, Digital Media, Vinyl…) — jamais lu avant ce correctif alors que
                // "format" est présent sur ce même nœud medium déjà parcouru pour track/discNo.
                String fmt = JsonText.of(medium.path("format"), "").trim();
                if (!fmt.isBlank() && info.media.isBlank()) info.media = fmt;
                break;
            }
        }
    }

    private void fillTrackPositionFromRelease(String recordingMbid, String releaseMbid, TagInfo info) {
        try {
            ReleaseTracklist tl = lookupRelease(releaseMbid);
            if (tl == null || tl.tracks().isEmpty()) return;
            long discCount = tl.tracks().stream().mapToInt(ReleaseTrack::disc).distinct().filter(d -> d > 0).count();
            for (ReleaseTrack t : tl.tracks()) {
                if (recordingMbid.equals(t.recordingMbid())) {
                    info.track      = String.valueOf(t.trackNo());
                    info.trackTotal = String.valueOf(t.trackTotal());
                    if (info.releaseTrackMbid.isBlank() && !t.trackMbid().isBlank()) info.releaseTrackMbid = t.trackMbid();
                    if (info.discSubtitle.isBlank() && !t.discTitle().isBlank())     info.discSubtitle     = t.discTitle();
                    if (t.disc() > 0) {
                        info.discNo    = String.valueOf(t.disc());
                        info.discTotal = String.valueOf(discCount);
                    }
                    break;
                }
            }
        } catch (Exception ignored) {}
    }

    // ── Recherche d'une release par nom d'album ───────────────────────────────

    /**
     * Cherche la meilleure release MB pour un nom d'album donné.
     * @param albumName  nom de l'album (dossier ou tag existant)
     * @param artistHint artiste indicatif — ignoré pour Various Artists
     * @return releaseMbid si score ≥ 70, sinon null
     */
    public String searchBestRelease(String albumName, String artistHint) throws Exception {
        if (albumName == null || albumName.isBlank()) return null;
        StringBuilder q = new StringBuilder("release:\"").append(escapeLucene(albumName)).append("\"");
        if (artistHint != null && !artistHint.isBlank()
                && !"Various Artists".equalsIgnoreCase(artistHint)
                && !Config.get().vaName().equalsIgnoreCase(artistHint)) {
            q.append(" AND artist:\"").append(escapeLucene(artistHint)).append("\"");
        }
        String url = mbBaseUrl() + "/release?query="
                + URLEncoder.encode(q.toString(), StandardCharsets.UTF_8)
                + "&limit=5&fmt=json";
        HttpResponse<String> resp = getWithRetry(url);
        if (resp == null) return null;
        JsonNode root  = mapper.readTree(resp.body());
        JsonNode list  = root.path("releases");
        if (!list.isArray() || list.isEmpty()) return null;
        JsonNode best  = list.get(0);
        int      score = best.path("score").asInt(0);
        if (score < 70) return null;
        return JsonText.of(best.path("id"), "").trim();
    }

    /** Releases dont le TITRE correspond à {@code albumName} (recherche MusicBrainz, score ≥ 90), meilleures d'abord. */
    public List<ReleaseRef> searchReleasesByTitle(String albumName, int limit) throws Exception {
        if (albumName == null || albumName.isBlank()) return List.of();
        String q = "release:\"" + escapeLucene(albumName) + "\"";
        String url = mbBaseUrl() + "/release?query=" + URLEncoder.encode(q, StandardCharsets.UTF_8)
                + "&limit=" + Math.max(1, Math.min(limit, 25)) + "&fmt=json";
        HttpResponse<String> resp = getWithRetry(url);
        if (resp == null) return List.of();
        List<ReleaseRef> out = new ArrayList<>();
        for (JsonNode rel : mapper.readTree(resp.body()).path("releases")) {
            if (rel.path("score").asInt(0) < 90) continue;
            out.add(new ReleaseRef(JsonText.of(rel.path("id"), "").trim(), JsonText.of(rel.path("title"), "").trim(), List.of()));
        }
        return out;
    }

    /**
     * Releases dont le titre correspond à {@code albumName}, de l'artiste {@code artist} s'il est donné (ignoré pour
     * « Various Artists »), avec le nombre de pistes de chaque disque — pour l'identification par album entier
     * (voir AlbumFirst). Score MusicBrainz ≥ 80 ; le vrai tri se fait ensuite sur les pistes.
     */
    public List<ReleaseRef> searchReleases(String albumName, String artist, int limit) throws Exception {
        if (albumName == null || albumName.isBlank()) return List.of();
        StringBuilder q = new StringBuilder("release:\"").append(escapeLucene(albumName)).append("\"");
        if (artist != null && !artist.isBlank() && !"Various Artists".equalsIgnoreCase(artist)
                && !Config.get().vaName().equalsIgnoreCase(artist)) {
            q.append(" AND artist:\"").append(escapeLucene(artist)).append("\"");
        }
        String url = mbBaseUrl() + "/release?query=" + URLEncoder.encode(q.toString(), StandardCharsets.UTF_8)
                + "&limit=" + Math.max(1, Math.min(limit, 25)) + "&fmt=json";
        HttpResponse<String> resp = getWithRetry(url);
        if (resp == null) return List.of();
        List<ReleaseRef> out = new ArrayList<>();
        for (JsonNode rel : mapper.readTree(resp.body()).path("releases")) {
            if (rel.path("score").asInt(0) < 80) continue;
            List<Integer> counts = new ArrayList<>();
            for (JsonNode medium : rel.path("media")) counts.add(medium.path("track-count").asInt(0));
            out.add(new ReleaseRef(JsonText.of(rel.path("id"), "").trim(), JsonText.of(rel.path("title"), "").trim(), counts));
        }
        return out;
    }

    // ── Identification d'album par TOC (façon "Albunack Disc IDs" de SongKong) ───────────────

    /** Une release qui contient un enregistrement donné, avec le nombre de pistes de chacun de ses disques. */
    public record ReleaseRef(String releaseMbid, String title, java.util.List<Integer> trackCounts) {}

    /** Releases (jusqu'à 100) qui contiennent cet enregistrement — pour retrouver, parmi elles, celle qui est commune à
     *  plusieurs pistes d'un même CD (une compilation, là où chaque titre renvoie d'abord son album d'origine). */
    public List<ReleaseRef> releasesOfRecording(String recordingMbid) throws Exception {
        if (recordingMbid == null || recordingMbid.isBlank()) return List.of();
        String url = mbBaseUrl() + "/release?recording=" + URLEncoder.encode(recordingMbid, StandardCharsets.UTF_8)
                + "&inc=media&limit=100&fmt=json";
        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();
        List<ReleaseRef> out = new ArrayList<>();
        for (JsonNode rel : mapper.readTree(response.body()).path("releases")) {
            List<Integer> counts = new ArrayList<>();
            for (JsonNode medium : rel.path("media")) counts.add(medium.path("track-count").asInt(0));
            out.add(new ReleaseRef(JsonText.of(rel.path("id"), "").trim(), JsonText.of(rel.path("title"), "").trim(), counts));
        }
        return out;
    }

    /** Une édition d'un groupe de parutions (voir {@link #releasesOfGroup}). */
    public record GroupRelease(String releaseMbid, String title, String status, String country, String date,
                               java.util.List<String> formats, java.util.List<Integer> trackCounts) {
        public int totalTracks() { int n = 0; for (int c : trackCounts) n += c; return n; }
    }

    /** Toutes les éditions (jusqu'à 100) d'un groupe de parutions, avec statut, pays, date, supports et nombre de pistes —
     *  pour trouver l'édition qui contient TOUS les morceaux d'un dossier dont les pistes sont éparpillées sur plusieurs. */
    public List<GroupRelease> releasesOfGroup(String releaseGroupMbid) throws Exception {
        if (releaseGroupMbid == null || releaseGroupMbid.isBlank()) return List.of();
        String url = mbBaseUrl() + "/release?release-group=" + URLEncoder.encode(releaseGroupMbid.trim().toLowerCase(java.util.Locale.ROOT),
                StandardCharsets.UTF_8) + "&inc=media&limit=100&fmt=json";
        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();
        List<GroupRelease> out = new ArrayList<>();
        for (JsonNode rel : mapper.readTree(response.body()).path("releases")) {
            List<Integer> counts = new ArrayList<>();
            List<String> formats = new ArrayList<>();
            for (JsonNode medium : rel.path("media")) {
                counts.add(medium.path("track-count").asInt(0));
                String f = JsonText.of(medium.path("format"), "").trim();
                if (!f.isBlank()) formats.add(f);
            }
            out.add(new GroupRelease(JsonText.of(rel.path("id"), "").trim(), JsonText.of(rel.path("title"), "").trim(),
                    JsonText.of(rel.path("status"), "").trim(), JsonText.of(rel.path("country"), "").trim(),
                    JsonText.of(rel.path("date"), "").trim(), formats, counts));
        }
        return out;
    }

    /** Releases qui portent EXACTEMENT ce Disc ID (calculé depuis les secteurs réels d'un CD physique, voir
     *  {@code CdRipper.Toc.discId()}). Liste vide si le disque n'est pas connu de MusicBrainz (HTTP 404). */
    public List<DiscIdCandidate> lookupByDiscId(String discId) throws Exception {
        if (discId == null || discId.isBlank()) return List.of();
        String url = mbBaseUrl() + "/discid/" + URLEncoder.encode(discId, StandardCharsets.UTF_8)
                + "?fmt=json&cdstubs=no&inc=artist-credits";
        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();
        JsonNode root = mapper.readTree(response.body());
        List<DiscIdCandidate> out = new ArrayList<>();
        for (JsonNode rel : root.path("releases")) {
            String relMbid = JsonText.of(rel.path("id"), "").trim();
            String title   = JsonText.of(rel.path("title"), "").trim();
            for (JsonNode medium : rel.path("media")) {
                int tc = medium.path("track-count").asInt(0);
                for (JsonNode disc : medium.path("discs")) {
                    if (discId.equals(JsonText.of(disc.path("id"), "")))
                        out.add(new DiscIdCandidate(relMbid, title, tc, disc.path("sectors").asInt(0)));
                }
            }
        }
        return out;
    }

    /** Candidat brut renvoyé par lookupByToc() — l'appelant filtre sur trackCount avant d'aller
     *  chercher le détail complet via lookupRelease(releaseMbid). */
    public record DiscIdCandidate(String releaseMbid, String album, int trackCount, int sectors) {}

    private static final int CDDA_SECTORS_PER_SEC = 75; // standard CD-DA, invariant
    private static final int CDDA_LEAD_IN_SECTORS = 150; // 2s, invariant sur tout CD Audio

    /**
     * Identifie un album COMPLET (dossier sans piste manquante ni surnuméraire, ordre connu) via
     * le lookup FLOU documenté par MusicBrainz (paramètre toc=, voir
     * wiki.musicbrainz.org/Disc_ID_Calculation) — sans CD physique, sans reproduire l'algorithme
     * de hash exact (SHA-1 modifié, non trivial bit-à-bit depuis des fichiers déjà encodés) :
     * les offsets sont approximés depuis les DURÉES DE FICHIER (secondes → secteurs CDDA, 75/s),
     * et MusicBrainz fait lui-même la tolérance côté serveur. Testé en direct le 2026-08-16 avec
     * le TOC d'exemple de leur documentation (Nirvana "Nevermind") : la release est bien retrouvée.
     *
     * Inspiré des "Albunack Disc IDs" de SongKong (même principe : identifier un album entier via
     * nombre+durée des pistes plutôt qu'une empreinte audio piste par piste) mais construit sur
     * l'API MusicBrainz publique existante — leur serveur Albunack lui-même est propriétaire, non
     * documenté, non accessible à un tiers.
     *
     * @param trackDurationsSec durées en secondes, DANS L'ORDRE des pistes (position 1..N)
     */
    public List<DiscIdCandidate> lookupByToc(List<Integer> trackDurationsSec) throws Exception {
        // MusicBrainz exige au moins 2 pistes pour un TOC — en dessous, aucune information
        // discriminante par rapport à une simple recherche texte/AcoustID déjà tentée avant ce
        // repli dans le pipeline appelant.
        if (trackDurationsSec == null || trackDurationsSec.size() < 2) return List.of();

        List<Integer> offsets = new ArrayList<>();
        int cursor = CDDA_LEAD_IN_SECTORS;
        for (int durSec : trackDurationsSec) {
            offsets.add(cursor);
            cursor += Math.max(1, durSec) * CDDA_SECTORS_PER_SEC;
        }
        int totalSectors = cursor;

        StringBuilder toc = new StringBuilder();
        toc.append(1).append(' ').append(trackDurationsSec.size()).append(' ').append(totalSectors);
        for (int off : offsets) toc.append(' ').append(off);

        // "-" : discid placeholder volontairement invalide — on ne connaît jamais le vrai hash
        // (jamais de CD physique ici), seul le paramètre toc= compte pour le lookup flou.
        String url = mbBaseUrl() + "/discid/-?toc="
                + URLEncoder.encode(toc.toString(), StandardCharsets.UTF_8)
                + "&fmt=json&cdstubs=no&inc=artist-credits";

        HttpResponse<String> response = getWithRetry(url);
        if (response == null) return List.of();

        JsonNode root = mapper.readTree(response.body());
        List<DiscIdCandidate> out = new ArrayList<>();
        for (JsonNode rel : root.path("releases")) {
            String relMbid = JsonText.of(rel.path("id"), "").trim();
            String title   = JsonText.of(rel.path("title"), "").trim();
            for (JsonNode medium : rel.path("media")) {
                int tc = medium.path("track-count").asInt(0);
                for (JsonNode disc : medium.path("discs")) {
                    out.add(new DiscIdCandidate(relMbid, title, tc, disc.path("sectors").asInt(0)));
                }
            }
        }
        return out;
    }

    // ── Lookup d'une release complète (tracklist) ─────────────────────────────

    /** trackMbid = "MusicBrainz Release Track Id" (la piste DANS cette parution, distinct de
     *  recordingMbid) ; discTitle = titre du disque (media[].title), souvent vide. */
    public record ReleaseTrack(int disc, int trackNo, int trackTotal, String title,
                               String artist, String recordingMbid, int lengthMs, String artistMbid,
                               String trackMbid, String discTitle) {}

    public record ReleaseTracklist(String releaseMbid, String album, String albumArtist,
                                   String albumArtistSort, String year, String releaseGroupMbid,
                                   boolean isCompilation, List<ReleaseTrack> tracks,
                                   String country, String barcode, String releaseStatus,
                                   String label, String catalogNo, String script,
                                   String albumArtistMbid, String releaseType, String originalYear,
                                   TagInfo releaseMeta) {}

    /** Réponse brute de {@link #lookupRelease} (même URL, donc même cache) — pour qui a besoin des crédits d'artiste complets
     *  (noms + « feat. », « & »…), que ReleaseTracklist réduit au premier nom. {@code null} si introuvable. */
    public String lookupReleaseJson(String releaseMbid) throws Exception {
        return getBodyCached(mbBaseUrl() + "/release/" + releaseMbid.trim()
                + "?fmt=json&inc=recordings+artist-credits+release-groups+labels");
    }

    public ReleaseTracklist lookupRelease(String releaseMbid) throws Exception {
        // +labels : sinon label/catalogNo restent structurellement vides pour tout fichier
        // identifié par ce chemin "album en bloc" (le principal sur un scan par dossier) — même
        // JSON déjà récupéré ici, juste jamais lu pour ces champs avant ce correctif (comparé à
        // Picard sur un même fichier : pays/code-barres/statut/label/catalogue/script/MBID artiste
        // release manquaient systématiquement alors que MusicBrainz les fournit bel et bien).
        String url = mbBaseUrl() + "/release/" + releaseMbid.trim().toLowerCase(java.util.Locale.ROOT)   // voir IdCase
                + "?fmt=json&inc=recordings+artist-credits+release-groups+labels";

        String body = getBodyCached(url);
        if (body == null) return null;

        JsonNode root = mapper.readTree(body);
        return parseReleaseTracklist(releaseMbid, root);
    }

    /** Extraction commune à lookupRelease() et parseReleaseFromCache() (même forme de JSON) —
     *  réutilise extractSecondaryTypes()/extractReleaseDetails() (mêmes champs, même logique que
     *  les deux autres chemins d'identification) via un TagInfo jetable plutôt que dupliquer leur
     *  contenu ici. */
    private ReleaseTracklist parseReleaseTracklist(String releaseMbid, JsonNode root) {
        String album     = JsonText.of(root.path("title"), "").trim();
        String date      = JsonText.of(root.path("date"), "");
        String year      = date.length() >= 4 ? date.substring(0, 4) : date;
        String rgMbid    = JsonText.of(root.path("release-group").path("id"), "").trim();

        String albumArtist     = "";
        String albumArtistSort = "";
        JsonNode ac = root.path("artist-credit");
        if (ac.isArray() && !ac.isEmpty()) {
            albumArtist     = JsonText.of(ac.get(0).path("name"), "").trim();
            albumArtistSort = JsonText.of(ac.get(0).path("artist").path("sort-name"), "").trim();
        }

        TagInfo tmp = new TagInfo();
        tmp.albumArtist = albumArtist;
        extractSecondaryTypes(root, tmp); // isCompilation/isLive/isSoundtrack/isGreatestHits + releaseType
        extractReleaseDetails(root, tmp); // script/country/barcode/status/label/catalogNo/albumArtistMbid
        String frd = JsonText.of(root.path("release-group").path("first-release-date"), "").trim();
        if (frd.length() >= 4) tmp.originalYear = frd.substring(0, 4);
        tmp.originalDate = fullDate(frd);
        tmp.year = year;
        tmp.date = fullDate(date);

        List<ReleaseTrack> tracks = parseTracks(root.path("media"), albumArtist);
        // tmp (releaseMeta) porte TOUS les champs de parution extraits ci-dessus — les appelants le
        // fusionnent via TagInfo.applyReleaseLevelFrom() au lieu de recopier chacun leur propre
        // sous-liste de champs (voir sa Javadoc).
        return new ReleaseTracklist(releaseMbid, album, albumArtist, albumArtistSort,
                                    year, rgMbid, "1".equals(tmp.isCompilation), tracks,
                                    tmp.country, tmp.barcode, tmp.releaseStatus,
                                    tmp.label, tmp.catalogNo, tmp.script,
                                    tmp.albumArtistMbid, tmp.releaseType, tmp.originalYear, tmp);
    }

    /** Parse le tableau "media" (disques + pistes) d'une réponse MB release, avec durée (lengthMs). */
    private List<ReleaseTrack> parseTracks(JsonNode media, String albumArtist) {
        List<ReleaseTrack> tracks = new ArrayList<>();
        if (media.isArray()) {
            int discCount = media.size();
            for (JsonNode medium : media) {
                int disc       = medium.path("position").asInt(1);
                int trackTotal = medium.path("track-count").asInt(0);
                String discTitle = JsonText.of(medium.path("title"), "").trim();
                for (JsonNode t : medium.path("tracks")) {
                    int    pos      = t.path("position").asInt(0);
                    String tTitle   = JsonText.of(t.path("title"), "").trim();
                    String recMbid  = JsonText.of(t.path("recording").path("id"), "").trim();
                    int    lengthMs = t.path("length").asInt(0);
                    // Pistes sans durée (souvent les vinyles : « A3 » de Dutty Rock) : celle de l'enregistrement.
                    if (lengthMs <= 0) lengthMs = t.path("recording").path("length").asInt(0);
                    String tArtist     = "";
                    String tArtistMbid = "";
                    JsonNode tac = t.path("recording").path("artist-credit");
                    if (tac.isArray() && !tac.isEmpty()) {
                        tArtist     = JsonText.of(tac.get(0).path("name"), "").trim();
                        tArtistMbid = JsonText.of(tac.get(0).path("artist").path("id"), "").trim();
                    }
                    tracks.add(new ReleaseTrack(discCount > 1 ? disc : 0, pos, trackTotal,
                                               tTitle, tArtist.isBlank() ? albumArtist : tArtist, recMbid, lengthMs,
                                               tArtistMbid, JsonText.of(t.path("id"), "").trim(), discTitle));
                }
            }
        }
        return tracks;
    }

    /** Désérialise un ReleaseTracklist depuis un JSON mis en cache (même format que lookupRelease). */
    public ReleaseTracklist parseReleaseFromCache(String json) {
        try {
            JsonNode root = mapper.readTree(json);
            String relMbid = JsonText.of(root.path("id"), "").trim();
            String album   = JsonText.of(root.path("title"), "").trim();
            if (relMbid.isBlank() || album.isBlank()) return null;
            return parseReleaseTracklist(relMbid, root);
        } catch (Exception e) { return null; }
    }

    // ── Lookup d'un recording par MBID ────────────────────────────────────────
    // Utilisé par AcoustIdClient après résolution AcoustID → MBID
    public TagInfo lookupRecording(String mbid) throws Exception {
        boolean mbGenres = Config.get().bool("mb.use_genres", false);
        // "labels" RETIRÉ : invalide pour la ressource recording côté API MB — "labels is not a
        // valid inc parameter for the recording resource" (HTTP 400), vérifié en direct, y compris
        // seul ou combiné à d'autres inc. Avant ce correctif, CET APPEL ÉCHOUAIT SYSTÉMATIQUEMENT
        // (100% des appels, silencieusement — getWithRetry() ne retente pas sur 400, renvoie juste
        // null, seul un System.out.println jamais visible en trace la cause) : aucun appelant de
        // lookupRecording() (vérification MBID existant, complétion album/année manquants) n'a
        // jamais reçu la moindre donnée. Contrepartie : label-info reste indisponible via cette
        // méthode (comme lookupRelease(), qui ne l'a jamais eu non plus) — pas un problème nouveau,
        // juste pas rattrapable ici sans casser l'appel entier pour tout le reste.
        String url = mbBaseUrl() + "/recording/" + mbid.trim()
                + "?fmt=json&inc=releases+media+artist-credits+release-groups+isrcs"
                + (mbGenres ? "+genres" : "")
                + "+artist-rels+recording-rels+work-rels";

        String body = getBodyCached(url);
        if (body == null) return null;
        // Corps réel de CE lookup (les appelants le mettent en cache persistant, voir TaggingWorker) : avant, lastRawJson
        // gardait le JSON d'une RECHERCHE précédente, ou restait vide, et c'est cela qu'on mémorisait comme « lookup ».
        lastRawJson = body;

        JsonNode rec = mapper.readTree(body);
        TagInfo info = new TagInfo();
        info.score         = 100;
        info.title         = JsonText.of(rec.path("title"), "").trim();
        info.comment       = JsonText.of(rec.path("disambiguation"), "").trim();
        info.recordingMbid = JsonText.of(rec.path("id"), "").trim();

        extractTrackArtists(rec.path("artist-credit"), info);

        JsonNode isrcsLookup = rec.path("isrcs");
        if (isrcsLookup.isArray() && !isrcsLookup.isEmpty()) info.isrc = JsonText.of(isrcsLookup.get(0), "").trim();
        int lengthMsLookup = rec.path("length").asInt(0);
        if (lengthMsLookup > 0) info.mbDurationSec = lengthMsLookup / 1000;

        JsonNode releases = rec.path("releases");
        boolean onlyOfficial = Config.get().bool("musicbrainz.only_official", true);
        JsonNode chosen = findBestRelease(releases, onlyOfficial);
        // Fallback : si aucune release "Official" trouvée, accepter n'importe quelle release
        // pour récupérer au moins l'album et l'année
        if (chosen == null) chosen = findBestRelease(releases, false);
        if (chosen != null) {
            info.releaseMbid      = JsonText.of(chosen.path("id"), "").trim();
            info.album            = JsonText.of(chosen.path("title"), "").trim();
            info.releaseGroupMbid = JsonText.of(chosen.path("release-group").path("id"), "").trim();
            String date = JsonText.of(chosen.path("date"), "");
            info.year = date.length() >= 4 ? date.substring(0, 4) : date;
                info.date = fullDate(date);

            JsonNode releaseCredits = chosen.path("artist-credit");
            if (releaseCredits.isArray() && !releaseCredits.isEmpty()) {
                JsonNode rac = releaseCredits.get(0);
                info.albumArtist     = JsonText.of(rac.path("name"), "").trim();
                info.albumArtistSort = JsonText.of(rac.path("artist").path("sort-name"), "").trim();
            }
            if (info.albumArtist.isBlank()) info.albumArtist = info.artist;

            info.language = JsonText.of(chosen.path("text-representation").path("language"), "").trim();
            extractSecondaryTypes(chosen, info);
            extractReleaseDetails(chosen, info);
            extractMediaInfo(chosen, info);

            // Avec inc=media (2026-12-05, pour noter les parutions d'après le n° de piste et le nombre de pistes du fichier),
            // le lookup donne bien la piste, mais seulement le disque qui la contient : le nombre de disques (et donc le n°
            // de disque d'un double album) vient toujours de la parution complète — même requête qu'avant, en cache de session.
            if (!info.releaseMbid.isBlank()) {
                fillTrackPositionFromRelease(info.recordingMbid, info.releaseMbid, info);
            }

            // Label/code-barres/statut/URLs manquants malgré une release trouvée : "labels"/
            // "url-rels" ne sont pas des inc= valides sur /recording (voir le commentaire au-dessus
            // de cette méthode), donc extractReleaseDetails(chosen, ...) ci-dessus n'a jamais pu les
            // voir — et la release EMBARQUÉE dans la réponse recording est de toute façon plus
            // sommaire qu'un vrai lookup /release (repéré en direct 2026-09-13 : label/code-barres/
            // statut présents côté MusicBrainz pour "Hurts – Wonderful Life '25" mais absents du
            // fichier tagué via ce chemin AcoustID → lookupRecording ; URLs officiel/Wikipedia trouvé
            // par le même audit, même cause). Un second appel LÉGER (juste labels+url-rels, pas tout
            // le reste déjà obtenu) comble ce trou spécifique à ce chemin, sans le payer sur les
            // autres (recherche texte/discid, qui demandent déjà +labels+url-rels dès le 1er appel).
            if (!info.releaseMbid.isBlank()
                    && (info.label.isBlank() || info.barcode.isBlank() || info.releaseStatus.isBlank()
                        || info.releaseOfficialUrl.isBlank() || info.releaseWikipediaUrl.isBlank())) {
                try {
                    String relUrl = mbBaseUrl() + "/release/" + info.releaseMbid + "?fmt=json&inc=labels+url-rels";
                    HttpResponse<String> relResp = getWithRetry(relUrl);
                    if (relResp != null) {
                        extractReleaseDetails(mapper.readTree(relResp.body()), info);
                    }
                } catch (Exception ignored) {
                    // best-effort — ne doit jamais faire échouer l'identification pour ces champs cosmétiques
                }
            }
        }
        // originalYear : date de première sortie du recording
        String frd = JsonText.of(rec.path("first-release-date"), "").trim();
        if (frd.length() >= 4 && info.originalYear.isBlank()) info.originalYear = frd.substring(0, 4);
        if (info.originalDate.isBlank()) info.originalDate = fullDate(frd);

        // Genres MB (folksonomy) — uniquement si mb.use_genres=true
        if (Config.get().bool("mb.use_genres", false)) {
            parseMbGenres(rec.path("genres"), info);
        }

        // Relations ARs (compositeur, chef d'orchestre, producteur…)
        extractRelations(rec.path("relations"), info);

        return info;
    }

    /** Une release parmi celles où un recording apparaît — voir {@link #lookupRecordingReleases}.
     *  Contrairement à {@link #lookupRecording}, qui n'en retient qu'une seule (via
     *  {@code findBestRelease}), ceci expose TOUTES les releases pour laisser l'appelant décider
     *  (ex. {@code ui.CompilationClusterWorker} cherche celle qui correspond à une série de
     *  compilation configurée par l'utilisateur). */
    public record RecordingRelease(String releaseId, String releaseTitle, String releaseGroupTitle,
                                    List<String> secondaryTypes, String country) {}

    /**
     * Comme {@link #lookupRecording}, mais retourne TOUTES les releases où l'enregistrement
     * apparaît (album studio original, compilations diverses…) au lieu d'en réduire une seule via
     * {@code findBestRelease}. Utilisé par {@code ui.CompilationClusterWorker} pour vérifier si un
     * recording déjà tagué existe aussi sur une compilation nommée que l'utilisateur a configurée.
     */
    public List<RecordingRelease> lookupRecordingReleases(String recordingMbid) throws Exception {
        if (recordingMbid == null || recordingMbid.isBlank()) return List.of();
        String url = mbBaseUrl() + "/recording/" + recordingMbid.trim()
                + "?fmt=json&inc=releases+release-groups";

        HttpResponse<String> response = getWithRetry(url);
        if (response == null) {
            // Échec DÉFINITIF (301/400/404…, pas un simple épuisement 503/429 ni une IOException
            // réseau, voir lastHttpErrorStatus) : marqueur JSON minimal plutôt que lastRawJson vide,
            // pour que CompilationClusterWorker.fetchRecordingReleasesCached() puisse quand même
            // mettre ce résultat (négatif) en cache et ne plus jamais requestionner ce recording
            // contre ce mirror — sinon un recording qui échoue en boucle est re-questionné à chaque
            // "Grouper par compilations" auto-déclenché après chaque sauvegarde, indéfiniment.
            lastRawJson = lastHttpErrorStatus != 0 ? "{\"releases\":[]}" : "";
            return List.of();
        }

        lastRawJson = response.body();
        return parseRecordingReleasesFromCache(lastRawJson);
    }

    /** Reparse une réponse déjà mise en cache par {@link #lookupRecordingReleases} (même motif que
     *  {@link #parseReleaseFromCache}) — évite un aller-retour réseau (et le rate-limit MB) pour un
     *  recording déjà vérifié lors d'une exécution précédente de l'outil. */
    public List<RecordingRelease> parseRecordingReleasesFromCache(String json) {
        try {
            JsonNode rec = mapper.readTree(json);
            JsonNode releases = rec.path("releases");
            if (!releases.isArray()) return List.of();

            List<RecordingRelease> result = new ArrayList<>();
            for (JsonNode release : releases) {
                JsonNode releaseGroup = release.path("release-group");
                List<String> secTypes = new ArrayList<>();
                for (JsonNode t : releaseGroup.path("secondary-types")) secTypes.add(t.asText());
                result.add(new RecordingRelease(
                        JsonText.of(release.path("id"), "").trim(),
                        JsonText.of(release.path("title"), "").trim(),
                        JsonText.of(releaseGroup.path("title"), "").trim(),
                        secTypes,
                        JsonText.of(release.path("country"), "").trim()));
            }
            return result;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Parse les genres folksonomy MB. Filtre par vote minimum et liste noire.
     * Format API : [{"name":"rock","count":15,"disambiguation":""},…]
     */
    /**
     * Peuple info.genre depuis la folksonomie MB (comme avant) et, en plus (2026-09-13), info.mood
     * si encore vide — sur la liste BRUTE complète, pas seulement les genres retenus après filtre
     * (un tag mood pertinent, ex. "melancholic", n'est pas forcément dans le top N genre). Aucun
     * appel réseau supplémentaire : ces tags sont déjà récupérés pour le genre, MusicBrainz étant le
     * premier maillon de la cascade d'identification (avant même Discogs/Last.fm) — donc le mood est
     * ici disponible plus tôt et sans coût, contrairement au chemin Last.fm dédié plus loin dans la
     * cascade (voir TaggingWorker : le if (best.mood.isBlank()) avant l'appel Last.fm rend cette
     * priorité automatique, sans changement nécessaire côté appelant).
     */
    private void parseMbGenres(JsonNode genres, TagInfo info) {
        if (!genres.isArray() || genres.isEmpty()) return;
        java.util.List<GenreFilter.Candidate> candidates = new java.util.ArrayList<>();
        java.util.List<String> rawNames = new java.util.ArrayList<>();
        for (JsonNode g : genres) {
            String name  = JsonText.of(g.path("name"), "").trim();
            int    count = g.path("count").asInt(0);
            candidates.add(new GenreFilter.Candidate(name, count));
            rawNames.add(name);
        }
        String joined = String.join(", ", GenreFilter.filter(candidates, Config.get().genreMaxCount()));
        if (!joined.isBlank()) info.genre = joined;
        if (info.mood.isBlank()) {
            String mood = MoodClassifier.classify(rawNames);
            if (!mood.isBlank()) info.mood = mood;
        }
    }

    /**
     * Parse les relations MB (artist-rels, recording-rels, work-rels) pour remplir compositeur,
     * chef d'orchestre, producteur, arrangeur, ingénieur du son, parolier, et l'œuvre liée
     * (Work MB — titre + MBID, relation "performance").
     * Défensif : ignore tous les champs manquants/inattendus.
     */
    private void extractRelations(JsonNode relations, TagInfo info) {
        if (!relations.isArray()) return;
        // Solistes "Instrument: Nom" (ex. "Piano: Glenn Gould") — accumulés ici puis joints une
        // seule fois à la fin (voir plus bas), pas directement dans info.performers à chaque tour
        // de boucle pour ne pas avoir à re-parser la chaîne déjà écrite à chaque nouvelle relation.
        List<String> performerCredits = new ArrayList<>();
        for (JsonNode rel : relations) {
            String type = JsonText.of(rel.path("type"), "").toLowerCase().trim();
            if (type.isBlank()) continue;

            // Relation URL de licence (Picard : `license`) — nœud "url", pas "artist".
            if ("license".equals(type)) {
                String lic = JsonText.of(rel.path("url").path("resource"), "").trim();
                if (!lic.isBlank() && info.license.isBlank()) info.license = lic;
                continue;
            }

            // "performance" a un nœud "work", pas "artist" — traité à part avant le switch
            // ci-dessous (qui suppose toujours un nœud "artist" et sinon ignore la relation).
            if ("performance".equals(type)) {
                JsonNode workNode = rel.path("work");
                String wTitle = JsonText.of(workNode.path("title"), "").trim();
                String wId    = JsonText.of(workNode.path("id"), "").trim();
                if (info.workMbid.isBlank() && !wTitle.isBlank() && !wId.isBlank()) {
                    info.work     = wTitle;
                    info.workMbid = wId;
                }
                continue;
            }

            // Les relations artist-rels ont un nœud "artist", les recording-rels ont "recording"
            JsonNode artistNode = rel.path("artist");
            if (artistNode.isMissingNode()) continue;
            String name     = JsonText.of(artistNode.path("name"), "").trim();
            String sortName = JsonText.of(artistNode.path("sort-name"), "").trim();
            if (name.isBlank()) continue;

            switch (type) {
                case "composer"                    -> { if (info.composer.isBlank())   { info.composer    = name; info.composerSort    = sortName; } }
                case "lyricist"                    -> { if (info.lyricist.isBlank())   { info.lyricist    = name; info.lyricistSort    = sortName; } }
                case "arranger"                    -> { if (info.arranger.isBlank())   { info.arranger    = name; info.arrangerSort    = sortName; } }
                case "conductor"                   -> { if (info.conductor.isBlank())  { info.conductor   = name; info.conductorSort   = sortName; } }
                case "producer"                    -> { if (info.producer.isBlank())   { info.producer    = name; info.producerSort    = sortName; } }
                case "mix"                         -> { if (info.mixer.isBlank())      { info.mixer       = name; info.mixerSort       = sortName; } }
                case "dj-mix", "mix-dj"            -> { if (info.djMixer.isBlank())    info.djMixer       = name; }
                // Types de relation Picard (picard/mbjson.py: _ARTIST_REL_TYPES) absents jusqu'ici :
                case "writer"                      -> { if (info.writer.isBlank())     info.writer        = name; }
                case "audio director", "video director" -> { if (info.director.isBlank()) info.director   = name; }
                case "instrument arranger", "orchestrator", "vocal arranger"
                                                   -> { if (info.arranger.isBlank())   { info.arranger    = name; info.arrangerSort    = sortName; } }
                case "librettist"                  -> { if (info.lyricist.isBlank())   { info.lyricist    = name; info.lyricistSort    = sortName; } }
                case "performing orchestra"        -> { if (info.orchestra.isBlank())  { info.orchestra   = name; info.orchestraSort   = sortName; } }
                case "ensemble"                    -> { if (info.ensemble.isBlank())   { info.ensemble    = name; info.ensembleSort    = sortName; } }
                case "choir", "chorus master"      -> { if (info.choir.isBlank())      { info.choir       = name; info.choirSort       = sortName; } }
                case "engineer", "recording", "mastering", "balance", "audio", "live sound", "sound"
                                                   -> { if (info.engineer.isBlank())   info.engineer      = name; }
                case "remixer"                     -> { if (info.remixer.isBlank())   { info.remixer     = name; info.remixerSort     = sortName; } }
                case "performer", "instrument", "vocal" -> {
                    // Ex. attributs=["piano"] → "Piano: Glenn Gould" ; relation "performer" pure
                    // (sans attribut, cas rare) → juste le nom, sans préfixe.
                    JsonNode attrs = rel.path("attributes");
                    String instrument = (attrs.isArray() && !attrs.isEmpty())
                            ? JsonText.of(attrs.get(0), "").trim() : "";
                    String credit = instrument.isBlank()
                            ? name
                            : Character.toUpperCase(instrument.charAt(0)) + instrument.substring(1) + ": " + name;
                    if (!credit.isBlank()) performerCredits.add(credit);
                    // "choir"/"ensemble" comme TYPE de relation (cases juste au-dessus, "chorus
                    // master" excepté) sont du code probablement mort côté MusicBrainz — vérifié
                    // contre picard/mbjson.py: _ARTIST_REL_TYPES (analyse du code source Picard
                    // cloné, 2026-09-18) : ni l'un ni l'autre n'y figure comme vrai type de relation.
                    // Le crédit chœur remonte en réalité ici, comme ATTRIBUT d'une relation
                    // "performer"/"vocal" (ex. "choir vocals") — routé en plus vers info.choir
                    // (champ dédié déjà câblé partout) plutôt que seulement noyé dans performers.
                    if (info.choir.isBlank() && instrument.toLowerCase().contains("choir")) {
                        info.choir = name;
                        info.choirSort = sortName;
                    }
                }
                default -> {}
            }
        }
        if (info.performers.isBlank() && !performerCredits.isEmpty()) {
            info.performers = String.join("; ", performerCredits);
        }
    }

    private static final java.util.regex.Pattern CLASSICAL_CATALOG_PATTERN = java.util.regex.Pattern.compile(
        "\\b(BWV|BuxWV|HWV|RV|Wq\\.?|Hob\\.[^,:;\\n]*|K\\.?V?|D\\.)\\s*\\d+[a-zA-Z]?\\b",
        java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern CLASSICAL_OPUS_PATTERN = java.util.regex.Pattern.compile(
        "\\bop\\.?\\s*\\d+[a-z]?(?:\\s*,?\\s*n[o°]\\.?\\s*\\d+)?\\b",
        java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Résout Opus/Catalogue (BWV, K., D....)/Mouvement/Œuvre globale à partir du Work MB déjà lié
     * à l'enregistrement ({@code info.workMbid}, rempli par {@link #extractRelations} via la
     * relation "performance" — voir son commentaire). Jusqu'à 2 requêtes MB supplémentaires
     * (cadencées comme tout le reste, voir {@link #getWithRetry}) : l'œuvre elle-même, puis son
     * œuvre parente si c'est un mouvement — la plupart des œuvres classiques hors mouvement (une
     * pièce pour piano seule, par ex.) n'en ont besoin que d'une.
     * <p>
     * Confirmé en direct sur l'API MB réelle (Beethoven Symphonie n°5, Brandebourgeois n°1 BWV
     * 1046) avant d'écrire ce code : la relation recording→work s'appelle "performance" ; un
     * mouvement pointe vers son œuvre parente via une relation "parts" de direction "backward"
     * (avec {@code ordering-key} = numéro du mouvement) ; l'œuvre parente liste ses mouvements via
     * les relations "parts" de direction "forward" (comptées pour le total) ; MusicBrainz n'a
     * PRESQUE JAMAIS d'attribut structuré "Opus number"/"Catalogue number" dans la pratique (les
     * deux œuvres testées n'avaient que l'attribut "Key") — l'opus/catalogue est en réalité
     * quasi-toujours intégré au TITRE de l'œuvre ("Symphony no. 5 in C minor, op. 67",
     * "Brandenburgisches Konzert Nr. 1 F-Dur, BWV 1046"), d'où l'extraction par regex en repli.
     * Limite connue : ne couvre que les catalogues les plus courants (BWV/K.V/D./Hob./RV/Wq/HWV/
     * BuxWV + "op."/"opus" générique) — un catalogue plus rare resterait vide, pas une erreur en
     * soi juste une couverture partielle assumée. {@code period}/{@code section}/{@code part*} ne
     * sont délibérément pas renseignés : rien dans le modèle de données MB ne les fournit de façon
     * fiable (période/époque musicale n'existe pas comme champ MB ; section d'opéra/partie sont un
     * niveau de granularité que "parts" ne distingue pas assez proprement pour être fiable).
     */
    public void resolveClassicalWork(TagInfo info, MetadataCache cache) throws Exception {
        if (info.workMbid.isBlank()) return;
        JsonNode work = fetchWork(info.workMbid, cache);
        if (work == null) return;
        // isClassical="1" DÉPLACÉ en fin de méthode (2026-09-13, voir sa nouvelle affectation
        // plus bas) : le mettre ici, dès qu'un Work MB existe, était une fausse coïncidence — le
        // type d'entité "Work" de MusicBrainz couvre TOUTE composition (une chanson pop a aussi
        // son Work, notamment pour le suivi des droits d'auteur), pas seulement le classique. Trouvé
        // en direct sur de vrais faux positifs : "Stromae – Alors on danse", "James Brown – I Feel
        // Good", "Anita Ward – Ring My Bell", "Foo Fighters – Run" tous marqués isClassical=1 avec
        // leur propre titre recopié tel quel dans le champ "work" — aucun rapport avec le classique.

        // Surnom (ex. "The Four Seasons" pour Vivaldi) — le champ "disambiguation" du Work MB EST
        // par convention son surnom usuel, vérifié en direct (Le quattro stagioni de Vivaldi :
        // disambiguation="The Four Seasons"). Jamais lu jusqu'ici : les 3 lectures existantes de
        // "disambiguation" dans ce fichier portent toutes sur la ressource RECORDING (→ info.comment),
        // jamais sur cette ressource WORK déjà récupérée ici pour tout fichier classique (2026-09-13,
        // trouvé par audit — zéro appel réseau de plus).
        String nickname = JsonText.of(work.path("disambiguation"), "").trim();
        if (!nickname.isBlank() && info.classicalNickname.isBlank()) info.classicalNickname = nickname;

        String catalogSourceTitle = JsonText.of(work.path("title"), "").trim();
        JsonNode parentRel = findPartsRelation(work.path("relations"), "backward");
        if (parentRel != null) {
            JsonNode parent = parentRel.path("work");
            String parentTitle = JsonText.of(parent.path("title"), "").trim();
            if (!parentTitle.isBlank()) {
                if (info.overallWork.isBlank()) info.overallWork = parentTitle;
                catalogSourceTitle = parentTitle; // opus/catalogue se lit sur l'œuvre globale

                int orderingKey = parentRel.path("ordering-key").asInt(0);
                if (orderingKey > 0 && info.movementNo.isBlank()) info.movementNo = String.valueOf(orderingKey);

                if (info.titleMovement.isBlank()) {
                    String own = JsonText.of(work.path("title"), "").trim();
                    String prefix = parentTitle + ":";
                    info.titleMovement = own.startsWith(prefix) ? own.substring(prefix.length()).trim() : own;
                }

                String parentId = JsonText.of(parent.path("id"), "").trim();
                if (info.movementTotal.isBlank() && !parentId.isBlank()) {
                    JsonNode parentWork = fetchWork(parentId, cache);
                    if (parentWork != null) {
                        int total = countPartsRelations(parentWork.path("relations"), "forward");
                        if (total > 0) info.movementTotal = String.valueOf(total);
                    }
                }
            }
        }

        extractOpusCatalog(work.path("attributes"), catalogSourceTitle, info);

        // Grouping (convention iTunes/Picard, sert au regroupement par œuvre dans un lecteur) —
        // simple copie de l'œuvre déjà résolue ci-dessus, jamais recopiée jusqu'ici malgré sa
        // présence en mémoire sur ce même TagInfo (2026-09-13, trouvé par audit — zéro appel réseau).
        if (info.grouping.isBlank()) {
            info.grouping = !info.overallWork.isBlank() ? info.overallWork : catalogSourceTitle;
        }

        // Preuve réelle de nature classique, pas juste "un Work existe" (voir commentaire plus
        // haut) : soit une structure en mouvements (relation "parts", quasi jamais présente hors
        // classique — symphonies, concertos, sonates...), soit un numéro de catalogue/opus détecté
        // (BWV/K./D./Hob./RV/Wq/HWV/BuxWV/opus, via attribut structuré MB ou motif du titre).
        if ((parentRel != null || !info.opus.isBlank() || !info.classicalCatalog.isBlank())
                && !ClassicalExceptions.isException(info.releaseMbid, info.releaseGroupMbid)) {
            info.isClassical = "1";
        }
    }

    private JsonNode fetchWork(String workMbid, MetadataCache cache) throws Exception {
        // Avant ce correctif : seule requête MB de tout le projet à ne jamais passer par
        // MetadataCache (contrairement à searchRecording()/lookupRelease()/lookupRecording(), qui
        // le font tous systématiquement) — pour une bibliothèque classique (l'usage même que cette
        // méthode cible), une symphonie de 4 mouvements refaisait un aller-retour réseau complet
        // vers MusicBrainz pour CHAQUE mouvement (et même deux fois par mouvement : l'œuvre elle-
        // même, puis l'œuvre globale parente si besoin du nombre total de mouvements), sans jamais
        // réutiliser un résultat déjà obtenu.
        String cacheKey = "work:" + workMbid.trim();
        String cached = cache.getLookup(cacheKey);
        if (cached != null) return mapper.readTree(cached);

        String url = mbBaseUrl() + "/work/" + workMbid.trim() + "?fmt=json&inc=work-rels";
        HttpResponse<String> resp = getWithRetry(url);
        if (resp == null) return null;
        cache.putLookup(cacheKey, resp.body());
        return mapper.readTree(resp.body());
    }

    private JsonNode findPartsRelation(JsonNode relations, String direction) {
        if (!relations.isArray()) return null;
        for (JsonNode rel : relations) {
            if ("parts".equals(JsonText.of(rel.path("type"), ""))
                    && direction.equals(JsonText.of(rel.path("direction"), ""))) {
                return rel;
            }
        }
        return null;
    }

    private int countPartsRelations(JsonNode relations, String direction) {
        if (!relations.isArray()) return 0;
        int n = 0;
        for (JsonNode rel : relations) {
            if ("parts".equals(JsonText.of(rel.path("type"), ""))
                    && direction.equals(JsonText.of(rel.path("direction"), ""))) n++;
        }
        return n;
    }

    /** Attribut structuré MB si présent (rare en pratique), sinon extraction par regex du titre —
     *  voir le commentaire de {@link #resolveClassicalWork}. */
    private void extractOpusCatalog(JsonNode attributes, String title, TagInfo info) {
        if (attributes.isArray()) {
            for (JsonNode attr : attributes) {
                String type  = JsonText.of(attr.path("type"), "");
                String value = JsonText.of(attr.path("value"), "").trim();
                if (value.isBlank()) continue;
                if (info.classicalCatalog.isBlank() && "Catalogue number".equalsIgnoreCase(type))
                    info.classicalCatalog = value;
                if (info.opus.isBlank() && "Opus number".equalsIgnoreCase(type))
                    info.opus = value;
            }
        }
        if (title == null || title.isBlank()) return;
        if (info.classicalCatalog.isBlank()) {
            var m = CLASSICAL_CATALOG_PATTERN.matcher(title);
            if (m.find()) info.classicalCatalog = m.group().trim();
        }
        if (info.opus.isBlank()) {
            var m = CLASSICAL_OPUS_PATTERN.matcher(title);
            if (m.find()) info.opus = m.group().trim();
        }
    }

    /**
     * Cherche un alias latin pour un artiste MB (translittération).
     * Essaie chaque locale de {@code preferredLocales} dans l'ordre, retourne le premier alias
     * trouvé, ou "" si aucune ne donne de résultat. Exemple : artiste MB "宇多田ヒカル" → alias
     * "Hikaru Utada" (locale=en).
     *
     * Repli sur "en" (si absente de la liste) puis sur n'importe quel alias déjà en écriture
     * latine si aucune locale demandée n'a rien donné — trouvé en vérifiant en direct sur
     * MusicBrainz (2026-07-10, artistes réels "蔡依林"/Jolin Tsai et "Ханна"/Hanna) que la
     * quasi-totalité des alias de romanisation sont tagués locale=en, quelle que soit la langue
     * de l'utilisateur — un alias "fr" (ou toute autre langue que l'anglais) spécifique existe
     * rarement. Sans ce repli, la translittération échouait silencieusement pour quasiment tout
     * le monde qui n'avait pas explicitement choisi "en", même avec la fonctionnalité activée et
     * un artistMbid valide — confirmé : zéro traduction réussie sur toute une session de plusieurs
     * jours avec locale=fr seule, malgré des dizaines d'artistes non-latins rencontrés qui ONT un
     * alias "en" utile. L'utilisateur peut maintenant lister plusieurs locales par ordre de
     * priorité plutôt que de dépendre uniquement de ce repli automatique.
     */
    public String lookupArtistAlias(String artistMbid, String[] preferredLocales) throws Exception {
        return lookupArtistAlias(artistMbid, preferredLocales, null);
    }

    /** Pareil, mais "" si {@code currentName} n'est ni le nom ni un alias de cet artiste (voir {@link #latinNameOf}). */
    public String lookupArtistAlias(String artistMbid, String[] preferredLocales, String currentName) throws Exception {
        if (artistMbid == null || artistMbid.isBlank()) return "";
        String url = mbBaseUrl() + "/artist/" + artistMbid.trim() + "?fmt=json&inc=aliases";
        HttpResponse<String> resp = getWithRetry(url);
        // Pas de réponse (miroir occupé, réseau) : null, pour que l'appelant ne retienne pas « aucun alias » pour toute la
        // session — il réessaiera au morceau suivant de cet artiste.
        if (resp == null) return null;
        return latinNameOf(mapper.readTree(resp.body()), preferredLocales, currentName);
    }

    /**
     * Le nom latin d'un artiste MusicBrainz (réponse {@code /artist/<id>?inc=aliases}) : un alias dans les locales voulues,
     * sinon « en », sinon tout alias « Artist name » latin, sinon — comme Picard — le nom de tri retourné
     * (« Nakamori, Akina » → « Akina Nakamori ») s'il est latin. "" s'il n'y en a aucun.
     */
    static String latinNameOf(JsonNode root, String[] preferredLocales) {
        return latinNameOf(root, preferredLocales, null);
    }

    /**
     * Comme ci-dessus, avec deux garde-fous trouvés le 2026-12-06 en essayant sur 228 fichiers déjà enregistrés :
     * <ul>
     *   <li>{@code currentName} (le nom à remplacer) doit être le nom ou un alias de CET artiste. Sinon le nom et
     *       l'identifiant du fichier ne désignent pas le même artiste (vieille identification fausse) et le nom n'est pas
     *       touché — « Султанка » serait devenu « David Gray », « カイロ » « Fabiana Cantilo ».</li>
     *   <li>Un nom MusicBrainz déjà latin est pris tel quel : « ジョン・リー・フッカー » → « John Lee Hooker », et non le
     *       pseudonyme « Birmingham Sam and his Magic Guitar », premier alias « en » venu.</li>
     * </ul>
     */
    static String latinNameOf(JsonNode root, String[] preferredLocales, String currentName) {
        if (currentName != null && !currentName.isBlank() && !isNameOf(root, currentName)) return "";
        String name = JsonText.of(root.path("name"), "").trim();
        if (!name.isBlank() && !TagEnrichment.hasNonLatinChars(name)
                && name.codePoints().anyMatch(cp -> Character.isLetter(cp) && cp <= 0x024F)) return name;
        String alias = latinAliasOf(root.path("aliases"), preferredLocales);
        return !alias.isBlank() ? alias : fromSortName(JsonText.of(root.path("sort-name"), ""));
    }

    /** {@code candidate} est-il le nom, le nom de tri ou un alias de cet artiste (casse, accents, espaces et ponctuation ignorés) ? */
    static boolean isNameOf(JsonNode root, String candidate) {
        String want = AlbumMatcher.norm(candidate).replace(" ", "");
        if (want.isEmpty()) return false;
        if (want.equals(AlbumMatcher.norm(JsonText.of(root.path("name"), "")).replace(" ", ""))) return true;
        if (want.equals(AlbumMatcher.norm(JsonText.of(root.path("sort-name"), "")).replace(" ", ""))) return true;
        for (JsonNode a : root.path("aliases"))
            if (want.equals(AlbumMatcher.norm(JsonText.of(a.path("name"), "")).replace(" ", ""))) return true;
        return false;
    }

    /** « Nakamori, Akina » → « Akina Nakamori », « Okean Elzy » tel quel ; "" si le nom de tri n'est pas en écriture latine. */
    static String fromSortName(String sort) {
        if (sort == null || sort.isBlank() || TagEnrichment.hasNonLatinChars(sort)
                || sort.codePoints().noneMatch(cp -> Character.isLetter(cp) && cp <= 0x024F)) return "";
        String s = sort.trim();
        int c = s.indexOf(", ");
        if (c > 0 && s.indexOf(", ", c + 2) < 0) return (s.substring(c + 2) + " " + s.substring(0, c)).trim();
        return s;
    }

    private static String latinAliasOf(JsonNode aliases, String[] preferredLocales) {
        if (!aliases.isArray() || aliases.isEmpty()) return "";

        java.util.List<String> locales = (preferredLocales == null || preferredLocales.length == 0)
                ? java.util.List.of("en") : java.util.Arrays.asList(preferredLocales);

        boolean hasEnglish = false;
        for (String locale : locales) {
            String prefix = locale == null ? "" : locale.trim().toLowerCase();
            if (prefix.isBlank()) continue;
            if ("en".equals(prefix)) hasEnglish = true;
            String result = findAliasByLocale(aliases, prefix);
            if (!result.isBlank()) return result;
        }

        if (!hasEnglish) {
            String result = findAliasByLocale(aliases, "en");
            if (!result.isBlank()) return result;
        }

        // Dernier repli : n'importe quel alias "Artist name" déjà en écriture latine, peu importe
        // son locale déclaré (certains alias utiles n'ont carrément pas de locale renseigné).
        String firstLatin = "";
        for (JsonNode alias : aliases) {
            String type = JsonText.of(alias.path("type"), "");
            String name = JsonText.of(alias.path("name"), "").trim();
            if (!name.isBlank() && "Artist name".equalsIgnoreCase(type) && !TagEnrichment.hasNonLatinChars(name)) {
                if (alias.path("primary").asBoolean(false)) return name;
                if (firstLatin.isEmpty()) firstLatin = name;
            }
        }
        return firstLatin;
    }

    /** Alias en écriture LATINE (c'est le but de la translittération) pour la locale demandée. Le drapeau
     *  « primary » de MusicBrainz départage : sans lui, le premier alias « en » venait en tête — « Cubic U »
     *  (alias secondaire) au lieu de « Hikaru Utada » (alias principal) pour 宇多田ヒカル, constaté sur l'API réelle. */
    static String findAliasByLocale(JsonNode aliases, String prefix) {
        String primaryTyped = "", anyTyped = "", primaryAny = "", anyAny = "";
        for (JsonNode alias : aliases) {
            String locale = JsonText.of(alias.path("locale"), "").toLowerCase();
            String type   = JsonText.of(alias.path("type"), "");
            String name   = JsonText.of(alias.path("name"), "").trim();
            if (name.isBlank() || !locale.startsWith(prefix) || TagEnrichment.hasNonLatinChars(name)) continue;
            boolean primary = alias.path("primary").asBoolean(false);
            boolean typed   = "Artist name".equalsIgnoreCase(type) || type.isBlank();
            if (typed && primary && primaryTyped.isEmpty()) primaryTyped = name;
            else if (typed && anyTyped.isEmpty())           anyTyped = name;
            else if (primary && primaryAny.isEmpty())       primaryAny = name;
            else if (anyAny.isEmpty())                      anyAny = name;
        }
        // Ordre : principal du bon type, puis tout alias du bon type, puis principal d'un autre type, puis le reste.
        if (!primaryTyped.isEmpty()) return primaryTyped;
        if (!anyTyped.isEmpty())     return anyTyped;
        if (!primaryAny.isEmpty())   return primaryAny;
        return anyAny;
    }

    /**
     * Recherche l'MBID d'un artiste par nom.
     * Utilisé en fallback quand un titre n'est pas dans MB (démo, bootleg) :
     * on récupère au moins l'artistMbid pour la pochette (FanArt/CAA).
     */
    public String searchArtistMbid(String artistName) throws Exception {
        if (artistName == null || artistName.isBlank()) return "";
        String url = mbBaseUrl() + "/artist?query=artist:"
                + URLEncoder.encode(escapeLucene(artistName), StandardCharsets.UTF_8)
                + "&limit=5&fmt=json";
        HttpResponse<String> resp = getWithRetry(url);
        if (resp == null) return "";
        return artistIdNamed(mapper.readTree(resp.body()).path("artists"), artistName);
    }

    /**
     * Le premier artiste de la réponse qui porte EXACTEMENT ce nom (ou l'a pour alias), casse, accents et ponctuation
     * ignorés. La note de MusicBrainz seule ne suffit pas : « La Meilleure Version de Moi-Même » (une série télé)
     * renvoyait le groupe néerlandais « Moi-Même » avec une note ≥ 80 (vu en direct le 2026-12-05).
     */
    static String artistIdNamed(JsonNode artists, String artistName) {
        String want = AlbumMatcher.norm(artistName);
        if (want.isEmpty() || !artists.isArray()) return "";
        for (JsonNode a : artists) {
            if (a.path("score").asInt(0) < 80) continue;
            boolean same = want.equals(AlbumMatcher.norm(JsonText.of(a.path("name"), "")));
            for (JsonNode alias : a.path("aliases")) {
                if (same) break;
                same = want.equals(AlbumMatcher.norm(JsonText.of(alias.path("name"), "")));
            }
            if (same) return JsonText.of(a.path("id"), "").trim();
        }
        return "";
    }
}
