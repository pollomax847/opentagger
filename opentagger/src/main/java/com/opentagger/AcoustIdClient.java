package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class AcoustIdClient {

    private static final String LOOKUP_URL = "https://api.acoustid.org/v2/lookup";

    private static final HttpClient http = HttpTimeouts.client();
    private final ObjectMapper mapper = new ObjectMapper();
    /**
     * Client MusicBrainz qui complète les tags. Jusqu'au 2026-12-05 c'était TOUJOURS un client à part, que personne ne
     * réglait : l'indice d'album (tag ou dossier, {@link MusicBrainzClient#setPreferredAlbum}) donné par TaggingWorker à SON
     * client n'arrivait jamais ici, et une piste reconnue par AcoustID recevait la parution choisie sans regarder l'album
     * du dossier. TaggingWorker passe maintenant son propre client (même fichier, mêmes indices).
     */
    private final MusicBrainzClient mbClient;

    public AcoustIdClient() { this(new MusicBrainzClient()); }

    /** Avec le client MusicBrainz de l'appelant, pour qu'il profite des indices déjà donnés (album, faits du fichier). */
    public AcoustIdClient(MusicBrainzClient mb) { this.mbClient = mb != null ? mb : new MusicBrainzClient(); }

    // Règle d'usage publiée par AcoustID (https://acoustid.org/webservice) : "Do not make more than 3
    // requests per second". Jusqu'au 2026-09-20 RIEN ne la respectait : seul fpcalc était limité
    // (acoustid.fpcalc_threads=2 processus en parallèle), pas les requêtes — sur des fichiers courts en
    // disque local, 2 fpcalc rapides + jusqu'à 3 appels identify() par fichier dans la cascade dépassent
    // facilement 3 requêtes/seconde, avec le risque de voir la clé d'application bridée/bloquée. Créneau
    // partagé par TOUTES les instances (lookup ET soumissions) : 350 ms entre deux départs ≈ 2,9 req/s.
    private static final long MIN_INTERVAL_MS = 350;
    private static long nextSlotMs = 0;

    /** Bloque jusqu'au prochain créneau autorisé (≤ 3 requêtes/s tous threads confondus). */
    static void throttle() throws InterruptedException {
        long delay;
        synchronized (AcoustIdClient.class) {
            long now  = System.currentTimeMillis();
            long slot = Math.max(now, nextSlotMs);
            nextSlotMs = slot + MIN_INTERVAL_MS;
            delay = slot - now;
        }
        if (delay > 0) Thread.sleep(delay);
    }

    /** Corps compressé en GZip — préféré par AcoustID (voir sa doc : les empreintes sont longues), vérifié en
     *  direct contre l'API réelle le 2026-09-20 (HTTP 200, mêmes résultats, corps ~25 % plus petit). */
    static byte[] gzip(String body) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bos)) {
            gz.write(body.getBytes(StandardCharsets.UTF_8));
        }
        return bos.toByteArray();
    }

    // Mémo par instance (une instance = un fichier en cours de traitement, voir TaggingWorker) : la cascade
    // appelle identify() jusqu'à 3 fois pour le MÊME fichier (avis de confirmation, essai normal, dernier
    // recours) — même empreinte, donc même réponse : inutile de refaire fpcalc + une requête à chaque fois.
    private String   memoKey  = null;
    private String   memoFingerprint = "";
    private JsonNode memoRoot = null;

    // Fingerprint du dernier fichier identifié — réutilisé pour remplir TagInfo.acoustidFingerprint
    private String lastFingerprint = "";
    private String lastAcoustId    = "";

    // Parutions et pistes demandées aussi (2026-12-05) : elles servent à choisir, parmi les enregistrements qu'une empreinte
    // désigne, celui qui ressemble au fichier (album, n° de piste, nombre de pistes), et au vote par dossier (AlbumVote).
    private static final String META_FULL = "recordings+releasegroups+releases+tracks+sources+compress";

    // Réponses par fichier (chemin + taille + date) partagées entre instances, 60 min : le vote par dossier (AlbumVote)
    // calcule l'empreinte de chaque fichier du dossier, et chacun repasse ensuite ici pour sa propre identification — sans
    // ce cache, deux calculs d'empreinte et deux requêtes par fichier. Borné (texte JSON, ~5–40 Ko par réponse).
    private static final long RESPONSE_TTL_MS = 60L * 60 * 1000;
    private static final int  RESPONSE_MAX_CHARS = 400_000;
    private static final java.util.LinkedHashMap<String, Object[]> RESPONSES =
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Object[]> e) { return size() > 300; }
            };

    private static Object[] cachedResponse(String fileKey) {
        synchronized (RESPONSES) {
            Object[] hit = RESPONSES.get(fileKey);
            if (hit == null) return null;
            if (System.currentTimeMillis() - (Long) hit[2] > RESPONSE_TTL_MS) { RESPONSES.remove(fileKey); return null; }
            return hit;
        }
    }

    private static void rememberResponse(String fileKey, String fingerprint, String body) {
        if (body == null || body.length() > RESPONSE_MAX_CHARS) return;
        synchronized (RESPONSES) { RESPONSES.put(fileKey, new Object[]{ fingerprint, body, System.currentTimeMillis() }); }
    }

    /**
     * POST d'un lookup AcoustID (créneau ≤ 3 req/s, corps gzip, jusqu'à 3 essais sur 429/5xx). Renvoie la
     * racine JSON quand {@code status == "ok"}, sinon {@code null} (message déjà loggé). Les erreurs
     * réseau/timeout (IOException) remontent à l'appelant, comme avant.
     */
    private JsonNode postLookup(String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(LOOKUP_URL))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Content-Encoding", "gzip")
                .header("User-Agent", Config.get().userAgent())
                .timeout(HttpTimeouts.apiCall())
                .POST(HttpRequest.BodyPublishers.ofByteArray(gzip(body)))
                .build();

        // Avant le 2026-09-20, toute réponse non-200 était avalée comme "aucun résultat" — indiscernable d'un
        // vrai "fichier inconnu" : un simple pic de charge suffisait à laisser des fichiers non identifiés.
        HttpResponse<String> response = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            throttle();
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
            int sc = response.statusCode();
            if (sc != 429 && sc < 500) break;
            System.out.println("  AcoustID : HTTP " + sc + " — nouvel essai " + (attempt + 1) + "/3");
            Thread.sleep(1000L << attempt);
        }
        if (response.statusCode() != 200) {
            System.out.println("  Erreur AcoustID : HTTP " + response.statusCode());
            return null;
        }
        JsonNode root = mapper.readTree(response.body());
        if (!"ok".equals(root.path("status").asText())) {
            System.out.println("  AcoustID erreur: " + JsonText.of(root.path("error").path("message"), "statut inconnu"));
            return null;
        }
        return root;
    }

    /**
     * Empreinte déjà calculée pour CE fichier (tel qu'il est sur le disque) par cette instance ou une autre, ou null. Sert à
     * l'envoyer à AcoustID après l'enregistrement (ContributionQueue) sans relancer fpcalc — comme Picard, qui garde
     * l'empreinte du scan pour « Soumettre les AcoustID ».
     */
    public String fingerprintFor(File fichier) {
        String fileKey = fichier.getAbsolutePath() + "|" + fichier.length() + "|" + fichier.lastModified();
        String key = memoKey, fp = memoFingerprint;
        if (fileKey.equals(key) && fp != null && !fp.isBlank()) return fp;
        Object[] shared = cachedResponse(fileKey);
        return shared != null && shared[0] instanceof String s && !s.isBlank() ? s : null;
    }

    public List<TagInfo> identify(File fichier) throws Exception {
        lastFingerprint = "";
        lastAcoustId    = "";
        lastAmbiguity   = null;

        // Sans clé configurée, la requête AcoustID échouerait de toute façon — éviter le calcul
        // d'empreinte (fpcalc, coûteux en CPU) ET l'appel réseau inutiles sur chaque fichier,
        // même pattern que DiscogsClient/FanArtClient/LastFmClient.
        if (Config.get().acoustidKey().isBlank()) return List.of();
        JsonNode root = lookupFile(fichier);
        return root == null ? List.of() : resultsFrom(root);
    }

    /** Réponse AcoustID complète pour ce fichier (mémo de l'instance, puis cache partagé, sinon fpcalc + requête) ;
     *  {@code null} si l'empreinte ou la requête a échoué. Remplit {@link #lastFingerprint}. */
    private JsonNode lookupFile(File fichier) throws Exception {
        String fileKey = fichier.getAbsolutePath() + "|" + fichier.length() + "|" + fichier.lastModified();
        if (fileKey.equals(memoKey) && memoRoot != null) {
            lastFingerprint = memoFingerprint;     // même fichier, même empreinte : réponse déjà en main
            return memoRoot;
        }
        Object[] shared = cachedResponse(fileKey);
        if (shared != null) {
            try {
                JsonNode root = mapper.readTree((String) shared[1]);
                lastFingerprint = (String) shared[0];
                memoKey = fileKey; memoFingerprint = lastFingerprint; memoRoot = root;
                return root;
            } catch (Exception ignored) {
                // illisible : on recalcule
            }
        }
        // 1. Générer l'empreinte audio avec fpcalc (JSON, max 120s comme Picard)
        Fingerprinter.Result fp;
        try {
            fp = Fingerprinter.compute(fichier);
        } catch (InterruptedException ie) {
            throw ie;
        } catch (Exception e) {
            System.out.println("  " + e.getMessage());
            return null;
        }
        lastFingerprint = fp.fingerprint();

        // 2. Envoyer l'empreinte à AcoustID avec meta complet (comme Picard)
        JsonNode root = postLookup("client=" + Config.get().acoustidKey()
                + "&duration=" + fp.duration()
                + "&fingerprint=" + URLEncoder.encode(fp.fingerprint(), StandardCharsets.UTF_8)
                + "&meta=" + META_FULL);
        if (root == null) return null;
        memoKey = fileKey; memoFingerprint = fp.fingerprint(); memoRoot = root;
        rememberResponse(fileKey, fp.fingerprint(), root.toString());
        return root;
    }

    /** Une parution sur laquelle figure un enregistrement que l'empreinte du fichier désigne (pour {@link AlbumVote}). */
    public record ReleaseHit(String recordingId, String recordingTitle, String releaseId, String releaseTitle,
                             int discNo, int trackNo, int trackCount) {}

    /**
     * Toutes les parutions des enregistrements que l'empreinte de ce fichier désigne avec une confiance d'au moins
     * {@code minScore} — {@code null} si l'empreinte n'a pas pu être obtenue (pas de clé, fpcalc ou AcoustID en échec),
     * liste vide si AcoustID ne connaît pas l'empreinte. La réponse est gardée : l'identification du fichier la réutilise.
     */
    public List<ReleaseHit> releaseHits(File fichier, double minScore) throws Exception {
        if (Config.get().acoustidKey().isBlank()) return null;
        JsonNode root = lookupFile(fichier);
        if (root == null) return null;
        return releaseHitsOf(root, minScore);
    }

    static List<ReleaseHit> releaseHitsOf(JsonNode root, double minScore) {
        List<ReleaseHit> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (JsonNode result : root.path("results")) {
            if (result.path("score").asDouble() < minScore) continue;
            for (JsonNode rec : result.path("recordings")) {
                String recId = JsonText.of(rec.path("id"), "").trim();
                if (recId.isBlank()) continue;
                String recTitle = JsonText.of(rec.path("title"), "").trim();
                for (JsonNode rg : rec.path("releasegroups")) {
                    for (JsonNode rel : rg.path("releases")) {
                        MatchScorer.ReleaseFacts rf = MatchScorer.fromAcoustIdRelease(rg, rel);
                        if (rf.id().isBlank() || !seen.add(recId + "|" + rf.id())) continue;
                        out.add(new ReleaseHit(recId, recTitle, rf.id(), rf.title(), rf.discNo(), rf.trackNo(), rf.trackCount()));
                    }
                }
            }
        }
        return out;
    }

    /**
     * Identification depuis un AcoustID DÉJÀ présent dans les tags du fichier ("Lookup by track ID" de la doc
     * AcoustID, {@code trackid=}) : aucun fpcalc, aucune empreinte à envoyer — SongKong fait exactement ça
     * (AcoustidHelper.getMusicBrainzAcoustidResultsFromCacheOrDb → lookupRecordingsForAcoustIds, par lots de
     * 10 + cache disque), Picard non. Option {@code acoustid.lookup_by_track_id} (voir TaggingWorker.tryAcoustId) :
     * gain de vitesse au prix de ne plus RE-vérifier l'audio réel — l'identifiant du tag est cru sur parole.
     */
    public List<TagInfo> identifyByTrackId(String acoustId) throws Exception {
        lastFingerprint = "";
        lastAcoustId    = acoustId == null ? "" : acoustId.trim();
        if (Config.get().acoustidKey().isBlank() || lastAcoustId.isBlank()) return List.of();
        JsonNode root = postLookup("client=" + Config.get().acoustidKey()
                + "&trackid=" + URLEncoder.encode(lastAcoustId, StandardCharsets.UTF_8)
                + "&meta=" + META_FULL);
        return root == null ? List.of() : resultsFrom(root);
    }

    /**
     * Enregistrements qu'AcoustID associe à une empreinte, avec titre/artistes/durée fournis DIRECTEMENT par
     * AcoustID ({@code meta=recordings}) — aucun aller-retour MusicBrainz, contrairement à
     * {@link #identify(File)} : c'est ce qu'il faut pour AUDITER un fichier (AudioTagAudit), où seule compte
     * la question "qu'est-ce que cet audio ?", pas de reconstituer des tags complets. Un résultat vide est un
     * vrai "empreinte inconnue" ; une panne (HTTP/JSON) lève une exception, pour ne jamais être prise pour
     * "inconnue" (voir postLookup(), qui renvoie null dans ce cas).
     */
    public List<AudioTagAudit.Candidate> lookupRecordings(Fingerprinter.Result fp) throws Exception {
        if (Config.get().acoustidKey().isBlank()) throw new IllegalStateException("clé AcoustID absente");
        JsonNode root = postLookup("client=" + Config.get().acoustidKey()
                + "&duration=" + fp.duration()
                + "&fingerprint=" + URLEncoder.encode(fp.fingerprint(), StandardCharsets.UTF_8)
                + "&meta=recordings");
        if (root == null) throw new java.io.IOException("AcoustID indisponible (voir le journal)");
        List<AudioTagAudit.Candidate> out = new ArrayList<>();
        for (JsonNode result : root.path("results")) {
            double score = result.path("score").asDouble();
            for (JsonNode rec : result.path("recordings")) {
                String title = JsonText.of(rec.path("title"), "");
                if (title.isBlank()) continue;
                StringBuilder artists = new StringBuilder();
                for (JsonNode a : rec.path("artists")) {
                    if (artists.length() > 0) artists.append(" & ");
                    artists.append(JsonText.of(a.path("name"), ""));
                }
                out.add(new AudioTagAudit.Candidate(artists.toString(), title, score,
                        rec.path("duration").asInt(0), JsonText.of(rec.path("id"), "")));
            }
        }
        out.sort((a, b) -> Double.compare(b.score(), a.score()));
        return out;
    }

    /**
     * MBID des enregistrements qu'AcoustID associe DÉJÀ à cette empreinte (score ≥ 0.9, quasi-identique) —
     * sert à ne PAS soumettre ce qu'AcoustID connaît déjà, comme Picard (picard/acoustid/manager.py :
     * Submission.is_submitted = "recordingid == orig_recordingid", l'enregistrement que le lookup avait
     * renvoyé pour cette empreinte). Un seul appel léger (meta=recordingids). Renvoie {@code null} si le
     * lookup a échoué (l'appelant décide alors : ne pas bloquer la soumission sur une panne réseau).
     */
    public java.util.Set<String> knownRecordingIds(Fingerprinter.Result fp) throws Exception {
        if (Config.get().acoustidKey().isBlank()) return null;
        JsonNode root = postLookup("client=" + Config.get().acoustidKey()
                + "&duration=" + fp.duration()
                + "&fingerprint=" + URLEncoder.encode(fp.fingerprint(), StandardCharsets.UTF_8)
                + "&meta=recordingids");
        if (root == null) return null;
        java.util.Set<String> known = new java.util.HashSet<>();
        for (JsonNode result : root.path("results")) {
            if (result.path("score").asDouble() < 0.9) continue;
            for (JsonNode rec : result.path("recordings")) {
                String id = JsonText.of(rec.path("id"), "").trim().toLowerCase(java.util.Locale.ROOT);
                if (!id.isBlank()) known.add(id);
            }
        }
        return known;
    }

    /** Deux morceaux DIFFÉRENTS à égalité pour la dernière empreinte (texte pour le journal), sinon {@code null}. */
    private String lastAmbiguity = null;

    public String lastAmbiguity() { return lastAmbiguity; }

    /** Suite commune à identify()/identifyByTrackId() : MBID candidats → tags complets MusicBrainz. */
    private List<TagInfo> resultsFrom(JsonNode root) {
        lastAmbiguity = null;
        List<MbidCandidate> mbids = rankCandidates(root, mbClient.fileFacts(), mbClient.preferredAlbum(), MatchScorer.Prefs.fromConfig());
        extractAcoustId(root);
        if (mbids.isEmpty()) return List.of();
        lastAmbiguity = ambiguityOf(lastRanked);
        if (lastAmbiguity != null) return List.of();

        // 4. Récupérer les tags complets depuis MusicBrainz pour les premiers MBIDs
        List<TagInfo> results = fetchBestFromMusicBrainz(mbids);

        if (!lastAcoustId.isBlank())
            results.forEach(t -> { if (t.acoustidId.isBlank()) t.acoustidId = lastAcoustId; });
        if (!lastFingerprint.isBlank())
            results.forEach(t -> { if (t.acoustidFingerprint.isBlank()) t.acoustidFingerprint = lastFingerprint; });
        return results;
    }

    /** Un MBID candidat : confiance AcoustID du résultat qui l'a produit et nombre de soumissions indépendantes
     *  (« sources ») ayant relié cette empreinte à cet enregistrement. Un faible nombre de sources n'est jamais un rejet
     *  (vérifié en direct le 2026-09-18 : un remix rare, correct, n'avait qu'une source) — voir {@link #rank}. */
    private record MbidCandidate(String mbid, double acoustidScore, int sources) {}

    /** Un enregistrement désigné par l'empreinte, avec ce qu'AcoustID en dit et sa note de classement. */
    record Ranked(String mbid, String title, String artist, double acoustidScore, int sources, double fit, double rank,
                  int lengthSec) {}

    // Poids du classement : confiance de l'empreinte × (base + ressemblance avec le fichier + nombre de soumissions).
    static final double RANK_BASE = 0.35, RANK_FIT = 0.50, RANK_SUPPORT = 0.15;
    /** Écart de note sous lequel deux morceaux différents sont jugés à égalité. */
    static final double AMBIGUITY_MARGIN = 0.03;

    /**
     * Classement des enregistrements qu'une empreinte désigne (2026-12-05, comparaison avec Picard). Avant : la confiance de
     * l'empreinte, puis le nombre de soumissions — mais tous les enregistrements d'un même résultat AcoustID ont la MÊME
     * confiance, et ce résultat mélange souvent l'original, des lives, des remixes… voire un autre morceau mal relié.
     * Maintenant chaque enregistrement est aussi comparé au fichier ({@link MatchScorer#pairFit} : titre, artiste, durée,
     * et sa meilleure parution — album du tag ou du dossier, n° et nombre de pistes, année). Le nombre de soumissions garde
     * un poids propre : un lien isolé (1 soumission, peut-être un fichier mal tagué soumis par quelqu'un) ne doit pas
     * l'emporter sur un lien confirmé 20 fois juste parce qu'il ressemble aux tags — les tags peuvent être faux.
     */
    static List<Ranked> rank(JsonNode root, MatchScorer.FileFacts facts, String albumHint, MatchScorer.Prefs prefs) {
        java.util.Map<String, double[]> agg = new java.util.LinkedHashMap<>();       // mbid → {score, sources, fit}
        java.util.Map<String, String[]> text = new java.util.HashMap<>();             // mbid → {titre, artiste}
        for (JsonNode result : root.path("results")) {
            double score = result.path("score").asDouble();
            if (score < 0.5) continue;                     // seuil de Picard : AcoustID peut donner 0,6-0,8 sur un fichier bruité
            for (JsonNode rec : result.path("recordings")) {
                String mbid = JsonText.of(rec.path("id"), "").trim();
                if (mbid.isBlank()) continue;
                String title = JsonText.of(rec.path("title"), "").trim();
                StringBuilder artist = new StringBuilder();
                JsonNode artists = rec.path("artists");
                for (int k = 0; k < artists.size(); k++) {          // « joinphrase » suit l'artiste qui la porte
                    JsonNode a = artists.get(k);
                    artist.append(JsonText.of(a.path("name"), ""));
                    if (k < artists.size() - 1) artist.append(JsonText.of(a.path("joinphrase"), " & "));
                }
                int len = (int) Math.round(rec.path("duration").asDouble(0));
                double fit;
                if (title.isBlank()) {
                    fit = 0.5;                             // enregistrement sans métadonnées chez AcoustID : neutre
                } else {
                    fit = -1;
                    for (JsonNode rg : rec.path("releasegroups"))
                        for (JsonNode rel : rg.path("releases"))
                            fit = Math.max(fit, MatchScorer.pairFit(facts, title, artist.toString(), len, albumHint,
                                    MatchScorer.fromAcoustIdRelease(rg, rel), prefs));
                    if (fit < 0) fit = MatchScorer.pairFit(facts, title, artist.toString(), len, albumHint, null, prefs);
                }
                int sources = rec.path("sources").asInt(0);
                double[] cur = agg.get(mbid);
                if (cur == null) agg.put(mbid, new double[]{ score, sources, fit, len });
                else { cur[0] = Math.max(cur[0], score); cur[1] = Math.max(cur[1], sources); cur[2] = Math.max(cur[2], fit); cur[3] = Math.max(cur[3], len); }
                if (!title.isBlank()) text.putIfAbsent(mbid, new String[]{ title, artist.toString() });
            }
        }
        double maxSources = 1;
        for (double[] v : agg.values()) maxSources = Math.max(maxSources, v[1]);
        List<Ranked> out = new ArrayList<>();
        for (var e : agg.entrySet()) {
            double[] v = e.getValue();
            double support = maxSources <= 1 ? 1 : Math.log1p(v[1]) / Math.log1p(maxSources);
            double rank = v[0] * (RANK_BASE + RANK_FIT * v[2] + RANK_SUPPORT * support);
            String[] t = text.getOrDefault(e.getKey(), new String[]{ "", "" });
            out.add(new Ranked(e.getKey(), t[0], t[1], v[0], (int) v[1], v[2], rank, (int) v[3]));
        }
        out.sort((a, b) -> {
            int c = Double.compare(b.rank(), a.rank());
            if (c != 0) return c;
            c = Double.compare(b.acoustidScore(), a.acoustidScore());
            return c != 0 ? c : Integer.compare(b.sources(), a.sources());
        });
        // Consensus : si un AUTRE morceau a au moins OUTNUMBERED fois plus de soumissions que celui qui ressemble le plus au
        // fichier (avec une empreinte aussi sûre), c'est lui qui passe en tête. Les tags peuvent être faux, et un lien isolé
        // peut venir d'un fichier tagué pareil — un fichier mal tagué soumis à AcoustID se « confirmerait » lui-même.
        // (Avant le 2026-12-05, le plus soumis était toujours pris à confiance égale : c'est ce qui reste ici.)
        if (out.size() > 1) {
            Ranked top = out.get(0);
            Ranked consensus = null;
            for (Ranked o : out.subList(1, out.size()))
                if (outnumbers(o, top) && (consensus == null || o.sources() > consensus.sources())) consensus = o;
            if (consensus != null) { out.remove(consensus); out.add(0, consensus); }
        }
        // Entre versions d'un même morceau, la durée départage (règle de MediaMonkey, déjà celle de l'appli après coup) :
        // une version dont la durée colle au fichier passe devant une version sans durée ou à côté, même plus soumise —
        // vu en direct (2026-12-05) : « Demons (a cappella) », sans durée, 49 soumissions, choisi contre « Demons » 248 s
        // (4 soumissions) pour un fichier de 250 s.
        if (out.size() > 1 && facts != null && facts.durationSec() > 0) {
            Ranked top = out.get(0);
            if (top.lengthSec() <= 0 || MatchScorer.lengthScore(facts.durationSec(), top.lengthSec()) < 0.5) {
                for (Ranked o : out.subList(1, out.size())) {
                    if (o.lengthSec() > 0 && MatchScorer.lengthScore(facts.durationSec(), o.lengthSec()) >= 0.8
                            && o.acoustidScore() >= top.acoustidScore() - 0.05
                            && !o.title().isBlank() && !top.title().isBlank()
                            && MatchScorer.titleScore(top.title(), o.title()) >= SAME_SONG) {
                        out.remove(o);
                        out.add(0, o);
                        break;
                    }
                }
            }
        }
        return out;
    }

    /** {@code o} est un autre morceau, au moins aussi sûr, relié {@value #OUTNUMBERED} fois plus souvent que {@code top}. */
    static boolean outnumbers(Ranked o, Ranked top) {
        return !o.title().isBlank() && !top.title().isBlank() && o.acoustidScore() >= 0.8
                && o.acoustidScore() >= top.acoustidScore() - 0.05
                && o.sources() >= OUTNUMBERED * Math.max(1, top.sources())
                && MatchScorer.titleScore(top.title(), o.title()) < SAME_SONG;
    }

    /** Un morceau différent relié au moins autant de fois plus souvent l'emporte sur la ressemblance aux tags (voir {@link #rank}). */
    static final int OUTNUMBERED = 4;
    /** Titres principaux au moins aussi proches : versions d'un même morceau (« Summer Sixteen » / « Summer Deep » : 0,57). */
    static final double SAME_SONG = 0.8;

    /**
     * Deux morceaux DIFFÉRENTS (titres principaux sans rapport) à quasi-égalité en tête, chacun avec une empreinte sûre, sans
     * que l'un soit nettement plus soumis que l'autre : rien ne permet de choisir — mieux vaut laisser SongRec (une autre
     * empreinte) ou le texte trancher que tirer à pile ou face (avant, le premier de la liste était pris). Des versions d'un
     * même morceau (live, remix, radio edit) ne sont pas une ambiguïté : la ressemblance (durée, titre complet, album) les
     * départage.
     */
    static String ambiguityOf(List<Ranked> ranked) {
        if (ranked.size() < 2) return null;
        Ranked top = ranked.get(0);
        if (top.title().isBlank()) return null;
        for (int i = 1; i < ranked.size(); i++) {
            Ranked o = ranked.get(i);
            if (o.title().isBlank() || o.acoustidScore() < 0.8) continue;
            if (MatchScorer.titleScore(top.title(), o.title()) >= SAME_SONG) continue;   // même morceau, autre version
            if (outnumbers(top, o) || outnumbers(o, top)) continue;                      // le consensus a tranché
            if (Math.abs(o.rank() - top.rank()) <= AMBIGUITY_MARGIN)
                return "« " + top.artist() + " – " + top.title() + " » (" + top.sources() + " soumission(s)) / « "
                        + o.artist() + " – " + o.title() + " » (" + o.sources() + ")";
        }
        return null;
    }

    private List<Ranked> lastRanked = List.of();

    private List<MbidCandidate> rankCandidates(JsonNode root, MatchScorer.FileFacts facts, String albumHint, MatchScorer.Prefs prefs) {
        lastRanked = rank(root, facts, albumHint, prefs);
        List<MbidCandidate> out = new ArrayList<>(lastRanked.size());
        for (Ranked r : lastRanked) out.add(new MbidCandidate(r.mbid(), r.acoustidScore(), r.sources()));
        return out;
    }

    /** Extrait le meilleur AcoustID track ID (résultat de score le plus élevé). */
    private void extractAcoustId(JsonNode root) {
        double bestScore = 0;
        for (JsonNode result : root.path("results")) {
            double score = result.path("score").asDouble();
            if (score > bestScore) {
                bestScore    = score;
                lastAcoustId = JsonText.of(result.path("id"), "");
            }
        }
    }

    /**
     * Tags complets MusicBrainz du premier candidat du classement ({@link #rank}) que MusicBrainz connaît — jusqu'à 3
     * essais, seulement pour passer un identifiant fusionné/supprimé chez MusicBrainz. TagInfo.score d'un lookup direct vaut
     * toujours 100 (pas de pertinence pour un lookup par identifiant) : c'est le classement qui a choisi.
     */
    private List<TagInfo> fetchBestFromMusicBrainz(List<MbidCandidate> mbids) {
        TagInfo best = null;
        int tries = Math.min(mbids.size(), 3);
        for (int i = 0; i < tries && best == null; i++) {
            MbidCandidate candidate = mbids.get(i);
            try {
                // Rate-limit MB : centralisé dans MusicBrainzClient.getWithRetry().
                TagInfo info = mbClient.lookupRecording(candidate.mbid());
                if (info != null && !info.title.isBlank()) {
                    info.acoustidConfidence = candidate.acoustidScore();
                    best = info;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.out.println("  MB lookup " + candidate.mbid() + " : " + e.getMessage());
            }
        }
        return best != null ? List.of(best) : List.of();
    }
}
