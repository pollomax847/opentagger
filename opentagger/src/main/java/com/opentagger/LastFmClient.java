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

public class LastFmClient {

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(LastFmClient.class.getName());
    private static final String BASE_URL = "https://ws.audioscrobbler.com/2.0/";

    // Classification mood (mots-clés → label) déplacée dans MoodClassifier (2026-09-13), partagée
    // avec MusicBrainzClient/DiscogsClient — voir sa Javadoc pour le pourquoi.

    private static final HttpClient http = HttpTimeouts.client();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Refus de la clé elle-même (2026-12-05) : depuis début décembre 2026, Last.fm répond 403 « Pro Required » (erreur 33)
     * à TOUTES les méthodes pour cette clé — plus de 100 000 appels refusés en deux jours, 4 par fichier, chacun attendu
     * pour rien. Erreurs 10 (clé invalide), 26 (clé suspendue) et 33 (Pro requis) visent la clé, pas la requête : au
     * premier refus de ce genre, Last.fm est coupé jusqu'au prochain démarrage (le cache reste servi), avec UN message
     * clair au lieu d'un avertissement par appel. Le prochain démarrage réessaie une fois.
     */
    private static volatile String keyRefused = null;

    /** Raison du refus de la clé par Last.fm, ou null si Last.fm répond normalement. */
    public static String keyRefused() { return keyRefused; }

    static void resetRefusalForTests() { keyRefused = null; }

    /** Codes d'erreur Last.fm qui visent la clé (toutes les requêtes échoueront) plutôt qu'une requête donnée. */
    static boolean isKeyLevelError(int code) { return code == 10 || code == 26 || code == 33; }

    /** Examine une réponse en erreur : si Last.fm refuse la clé, coupe Last.fm pour la session (une seule fois). */
    static void noteRefusal(int status, String body) {
        if (status == 200 || body == null || keyRefused != null) return;
        int code;
        String message;
        try {
            JsonNode root = new ObjectMapper().readTree(body);
            code = root.path("error").asInt(0);
            message = JsonText.of(root.path("message"), "").trim();
        } catch (Exception e) {
            return;
        }
        if (!isKeyLevelError(code)) return;
        synchronized (LastFmClient.class) {
            if (keyRefused != null) return;
            keyRefused = message.isBlank() ? "erreur " + code : message + " (erreur " + code + ")";
        }
        System.out.println("[OT] ⚠ Last.fm refuse la clé : " + keyRefused
                + " — Last.fm coupé jusqu'au prochain démarrage (genres, mood, biographies, écoutes : les autres sources prennent le relais)");
    }

    /** L'URL sans la valeur de api_key, pour les journaux (un secret n'a rien à faire dans un fichier journal). */
    static String withoutKey(URI uri) {
        return uri.toString().replaceAll("(api_key=)[^&]*", "$1…");
    }

    private String                       cachedTagsKey  = null;
    private List<GenreFilter.Candidate>  cachedTagsList = null;

    /** Enrichit le genre d'un TagInfo depuis les tags Last.fm. Ne modifie genre que si vide. */
    public void enrichGenres(TagInfo info, MetadataCache cache) throws Exception {
        if (!Config.get().lastfmEnabled()) return;
        // Sans clé configurée, la requête échouerait de toute façon — éviter l'appel réseau
        // inutile sur chaque fichier, même pattern que DiscogsClient/FanArtClient.
        if (Config.get().lastfmKey().isBlank()) return;
        if (!info.genre.isBlank()) return;

        List<GenreFilter.Candidate> allTags = fetchAllTags(info, cache);
        List<GenreFilter.Candidate> genreCandidates = new ArrayList<>();
        for (GenreFilter.Candidate c : allTags)
            if (!isMoodTag(c.name().toLowerCase())) genreCandidates.add(c);

        List<String> genres = GenreFilter.filter(genreCandidates, Config.get().genreMaxCount());
        if (!genres.isEmpty()) info.genre = joinGenres(genres);
    }

    /** Enrichit les URLs artiste depuis Last.fm (page Last.fm + lien Wikipedia si disponible), et
     *  sa biographie (bio.summary) en repli si Discogs n'en a pas fourni une (voir DiscogsClient.
     *  enrichArtistInfo(), appelé en premier dans la cascade TagEnrichment.enrichArtistInfo()). */
    public void enrichArtistUrls(TagInfo info, MetadataCache cache) throws Exception {
        if (!Config.get().lastfmEnabled()) return;
        if (!Config.get().lastfmArtistUrlsEnabled()) return;
        if (Config.get().lastfmKey().isBlank()) return;
        if (!info.artistOfficialUrl.isBlank() && !info.artistWikipediaUrl.isBlank() && !info.artistBio.isBlank()
                && !info.lastfmSimilarArtists.isBlank()) return;
        if (info.artist.isBlank()) return;

        // Clé de cache SANS l'api_key (contrairement à l'URL réellement appelée) — un secret n'a
        // rien à faire persisté dans le cache SQLite, et il n'a de toute façon aucune valeur
        // discriminante pour l'identité de la requête.
        String cacheKey = "lastfm:artistinfo:" + MetadataCache.queryHash(info.artist, "");
        JsonNode root = fetch(BASE_URL
            + "?method=artist.getInfo"
            + "&artist=" + encode(info.artist)
            + "&api_key=" + Config.get().lastfmKey()
            + "&format=json", cacheKey, cache);
        if (root == null) return;

        JsonNode artist = root.path("artist");
        if (info.artistOfficialUrl.isBlank()) {
            String url = JsonText.of(artist.path("url"), "").trim();
            if (!url.isBlank()) info.artistOfficialUrl = url;
        }
        // Last.fm inclut parfois un lien Wikipedia dans les "links"
        if (info.artistWikipediaUrl.isBlank()) {
            JsonNode links = artist.path("bio").path("links").path("link");
            if (links.isArray()) {
                for (JsonNode link : links) {
                    String href = JsonText.of(link.path("href"), "").trim();
                    if (href.contains("wikipedia.org")) {
                        info.artistWikipediaUrl = href;
                        break;
                    }
                }
            }
        }
        if (info.artistBio.isBlank()) {
            String summary = JsonText.of(artist.path("bio").path("summary"), "").trim();
            if (!summary.isBlank()) info.artistBio = cleanBio(summary);
        }
        // Artistes similaires — présents dans cette même réponse artist.getInfo (aucun appel de plus).
        if (info.lastfmSimilarArtists.isBlank()) {
            JsonNode sim = artist.path("similar").path("artist");
            if (sim.isArray()) {
                List<String> names = new ArrayList<>();
                for (JsonNode a : sim) {
                    String n = JsonText.of(a.path("name"), "").trim();
                    if (!n.isBlank() && names.size() < 5) names.add(n);
                }
                if (!names.isEmpty()) info.lastfmSimilarArtists = String.join("; ", names);
            }
        }
    }

    /**
     * URL de la page Last.fm de la piste (construite, sans appel réseau — motif public stable
     * {@code /music/ARTISTE/_/TITRE}, "+" pour les espaces) puis, si {@code lastfm.fetch_track_stats},
     * auditeurs distincts et écoutes globales via {@code track.getInfo} (mis en cache comme les autres
     * appels Last.fm). Ces trois champs sont GLOBAUX — distincts de lastfmPlayCount, l'écoute PERSONNELLE
     * de l'utilisateur (voir LastFmSyncWorker).
     */
    public void enrichTrackStats(TagInfo info, MetadataCache cache) throws Exception {
        if (!Config.get().lastfmEnabled()) return;
        if (Config.get().lastfmKey().isBlank()) return;
        if (info.artist.isBlank() || info.title.isBlank()) return;

        if (info.lastfmUrl.isBlank()) {
            info.lastfmUrl = "https://www.last.fm/music/" + encode(info.artist) + "/_/" + encode(info.title);
        }
        if (!Config.get().lastfmTrackStatsEnabled()) return;
        if (!info.lastfmListeners.isBlank() && !info.lastfmGlobalPlaycount.isBlank()) return;

        String cacheKey = "lastfm:trackinfo:" + MetadataCache.queryHash(info.artist, info.title);
        JsonNode root = fetch(BASE_URL
            + "?method=track.getInfo"
            + "&artist=" + encode(info.artist)
            + "&track="  + encode(info.title)
            + "&autocorrect=1"
            + "&api_key=" + Config.get().lastfmKey()
            + "&format=json", cacheKey, cache);
        if (root == null) return;
        JsonNode track = root.path("track");
        if (info.lastfmListeners.isBlank()) {
            String v = JsonText.of(track.path("listeners"), "").trim();
            if (v.matches("\\d+")) info.lastfmListeners = v;
        }
        if (info.lastfmGlobalPlaycount.isBlank()) {
            String v = JsonText.of(track.path("playcount"), "").trim();
            if (v.matches("\\d+")) info.lastfmGlobalPlaycount = v;
        }
        // L'URL renvoyée par Last.fm (après autocorrection d'orthographe) prime sur celle construite.
        String url = JsonText.of(track.path("url"), "").trim();
        if (url.startsWith("http")) info.lastfmUrl = url;
    }

    /** Last.fm ajoute systématiquement un lien de renvoi HTML en fin de résumé
     *  ("&lt;a href="...""&gt;Read more on Last.fm&lt;/a&gt;.") — retiré, ainsi que toute autre
     *  balise HTML éventuelle (le champ visé, TagInfo.artistBio, est du texte brut partout ailleurs). */
    private String cleanBio(String summary) {
        String s = summary.replaceAll("(?i)<a[^>]*>.*?</a>\\.?", "");
        s = s.replaceAll("<[^>]+>", "");
        return s.trim();
    }

    /** Enrichit le mood d'un TagInfo depuis les tags Last.fm. Ne modifie mood que si vide. */
    public void enrichMood(TagInfo info, MetadataCache cache) throws Exception {
        if (!Config.get().lastfmEnabled()) return;
        if (Config.get().lastfmKey().isBlank()) return;
        if (!info.mood.isBlank()) return;

        List<GenreFilter.Candidate> allTags = fetchAllTags(info, cache);
        List<String> names = new java.util.ArrayList<>();
        for (GenreFilter.Candidate c : allTags) {
            names.add(c.name());
            if (MoodClassifier.isInstrumentalTag(c.name())) info.isInstrumental = "1";
        }
        info.mood = MoodClassifier.classify(names);
    }

    /**
     * Enrichit les mots-clés (info.tags) depuis les mêmes tags Last.fm bruts déjà récupérés pour le
     * genre/mood — jusqu'ici calculés puis systématiquement jetés (enrichGenres()/enrichMood() ne
     * consomment cette liste QUE pour en dériver genre/mood, jamais les noms bruts eux-mêmes), champ
     * "Mots-clés" resté vide pour tout le monde malgré la donnée déjà en main (2026-09-13, trouvé
     * par audit). Gate indépendant de enrichGenres()/enrichMood() (qui s'arrêtent dès que genre/mood
     * sont déjà connus, souvent avant même d'arriver ici) — les mots-clés doivent rester tentés
     * même dans ce cas. fetchAllTags() est mis en cache par instance (voir son commentaire) : aucun
     * appel réseau de plus si enrichGenres()/enrichMood() ont déjà tourné juste avant sur le même
     * TagInfo/la même instance, comme c'est toujours le cas dans la cascade (TagEnrichment.
     * enrichGenre() puis enrichMood(), tous deux avec le même LastFmClient partagé pour ce fichier).
     */
    public void enrichTags(TagInfo info, MetadataCache cache) throws Exception {
        if (!Config.get().lastfmEnabled()) return;
        if (Config.get().lastfmKey().isBlank()) return;
        if (!info.tags.isBlank()) return;

        List<GenreFilter.Candidate> allTags = fetchAllTags(info, cache);
        if (allTags.isEmpty()) return;
        List<String> names = new ArrayList<>();
        for (GenreFilter.Candidate c : allTags) names.add(c.name());
        info.tags = joinGenres(names);
    }

    /** Récupère tous les tags bruts Last.fm avec leur popularité (morceau puis artiste en fallback). */
    private List<GenreFilter.Candidate> fetchAllTags(TagInfo info, MetadataCache cache) throws Exception {
        // Cache mémoire d'appel : évite deux requêtes réseau quand enrichGenres() et enrichMood()
        // sont appelés successivement SUR LA MÊME instance (voir doc de classe : jamais partagée
        // entre threads). Le cache SQLite ci-dessous (getRawTags) prend le relais entre pistes
        // différentes/instances différentes du même artiste — façon Picard, un seul cache réseau.
        String key = info.artist + "\0" + info.title;
        if (key.equals(cachedTagsKey)) return cachedTagsList;

        List<GenreFilter.Candidate> tags = List.of();
        if (!info.artist.isBlank() && !info.title.isBlank()) {
            String cacheKey = "lastfm:tags:track:" + MetadataCache.queryHash(info.artist, info.title);
            tags = getRawTags(BASE_URL
                + "?method=track.getTopTags"
                + "&artist=" + encode(info.artist)
                + "&track="  + encode(info.title)
                + "&api_key=" + Config.get().lastfmKey()
                + "&format=json", cacheKey, cache);
        }
        if (tags.isEmpty() && !info.artist.isBlank()) {
            String cacheKey = "lastfm:tags:artist:" + MetadataCache.queryHash(info.artist, "");
            tags = getRawTags(BASE_URL
                + "?method=artist.getTopTags"
                + "&artist="  + encode(info.artist)
                + "&api_key=" + Config.get().lastfmKey()
                + "&format=json", cacheKey, cache);
        }
        cachedTagsKey  = key;
        cachedTagsList = tags;
        return tags;
    }

    /** Last.fm renvoie un "count" de popularité relative (0-100) par tag — capturé pour GenreFilter. */
    private List<GenreFilter.Candidate> getRawTags(String url, String cacheKey, MetadataCache cache) throws Exception {
        JsonNode root = fetch(url, cacheKey, cache);
        List<GenreFilter.Candidate> result = new ArrayList<>();
        if (root == null) return result;

        JsonNode tagArray = root.path("toptags").path("tag");
        if (!tagArray.isArray() || tagArray.isEmpty())
            tagArray = root.path("tags").path("tag");
        if (!tagArray.isArray()) return result;

        for (JsonNode tag : tagArray) {
            String name  = JsonText.of(tag.path("name"), "").trim();
            int    count = tag.path("count").asInt(0);
            if (!name.isBlank() && name.length() > 2)
                result.add(new GenreFilter.Candidate(name, count));
        }
        return result;
    }

    /**
     * Requête HTTP avec mise en cache SQLite persistante façon Picard (QNetworkDiskCache met en
     * cache TOUT appel réseau uniformément, pas seulement MusicBrainz) — avant ce fix, chaque
     * piste d'un même artiste/album refaisait ces appels Last.fm à l'identique. cacheKey est
     * construit SANS l'api_key (contrairement à url) : un secret n'a rien à faire persisté dans
     * le cache, et il n'apporte aucune valeur discriminante pour l'identité de la requête.
     */
    private JsonNode fetch(String url, String cacheKey, MetadataCache cache) throws Exception {
        String cachedJson = cache.getLookup(cacheKey);
        if (cachedJson != null) {
            JsonNode cached = mapper.readTree(cachedJson);
            return cached.has("error") ? null : cached;
        }
        if (keyRefused != null) return null;   // clé refusée : aucun appel réseau, seul le cache sert

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", Config.get().userAgent())
                .timeout(HttpTimeouts.apiCall())
                .GET()
                .build();
        HttpResponse<String> response = sendWithThrottleRetry(request);
        if (response == null || response.statusCode() != 200) return null;
        JsonNode root = mapper.readTree(response.body());
        if (root.has("error")) return null;
        cache.putLookup(cacheKey, response.body());
        return root;
    }

    /**
     * Avant ce correctif : un 429 (quota Last.fm dépassé) ou toute autre erreur HTTP se traduisait
     * en simple `return null`, indiscernable dans les logs d'un "genre non trouvé" légitime. Une
     * seule retentative après le délai Retry-After (5s à défaut) suffit — Last.fm n'est qu'un
     * repli parmi d'autres dans TagEnrichment.enrichGenre, pas la source principale.
     */
    private HttpResponse<String> sendWithThrottleRetry(HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) {
            long waitMs = 5000;
            try {
                waitMs = Long.parseLong(response.headers().firstValue("Retry-After").orElse("5")) * 1000L;
            } catch (NumberFormatException ignored) {}
            LOG.info("Last.fm 429 (quota dépassé) — nouvelle tentative dans " + (waitMs / 1000) + "s");
            Thread.sleep(waitMs);
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        }
        if (response.statusCode() != 200) {
            noteRefusal(response.statusCode(), response.body());
            if (keyRefused == null) LOG.warning("Last.fm HTTP " + response.statusCode() + " : " + withoutKey(request.uri()));
        }
        return response;
    }

    /**
     * Récupère le classement des pistes les plus écoutées par {@code username} (user.getTopTracks),
     * jusqu'à {@code maxTracks} pistes (pagination automatique, 1000/page — plafond confirmé en
     * direct sur ws.audioscrobbler.com le 2026-08-29). Même architecture que
     * ListenBrainzClient.fetchTopRecordingCounts() (un seul fetch en masse plutôt qu'un appel par
     * fichier) — voir LastFmSyncWorker, son seul appelant.
     *
     * @return map recordingMbid → nombre d'écoutes (les pistes sans MBID résolu côté Last.fm — assez
     *         fréquent, la résolution dépend des tags du scrobble d'origine — sont ignorées, pas une
     *         erreur : rien à quoi les rattacher côté fichiers déjà identifiés par MBID).
     */
    public java.util.Map<String, Integer> fetchTopTrackCounts(String username) throws Exception {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        int perPage = 1000;
        int page = 1;
        // Sans plafond (plus de réglage « pistes max » depuis le 2026-10-03) ; garde-fou : 2 000 pages de 1000.
        while (page <= 2000) {
            if (keyRefused != null) throw new Exception("Last.fm refuse la clé : " + keyRefused);
            int want = perPage;
            String url = BASE_URL + "?method=user.gettoptracks&user=" + encode(username)
                    + "&api_key=" + Config.get().lastfmKey() + "&format=json"
                    + "&limit=" + want + "&page=" + page;

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", Config.get().userAgent())
                    .timeout(HttpTimeouts.apiCall())
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                noteRefusal(response.statusCode(), response.body());
                throw new Exception("Last.fm HTTP " + response.statusCode() + " : " + response.body());
            }

            JsonNode top = mapper.readTree(response.body()).path("toptracks");
            JsonNode tracks = top.path("track");
            if (!tracks.isArray() || tracks.isEmpty()) break;

            for (JsonNode t : tracks) {
                String mbid = JsonText.of(t.path("mbid"), "").trim();
                int    n    = t.path("playcount").asInt(0);
                if (!mbid.isBlank() && n > 0) counts.put(mbid, n);
            }

            // Fin du classement : dernière page annoncée par l'API (@attr.totalPages), sinon page incomplète.
            int totalPages = top.path("@attr").path("totalPages").asInt(-1);
            if (totalPages >= 0 ? page >= totalPages : tracks.size() < want) break;
            page++;
        }
        return counts;
    }

    private boolean isMoodTag(String t) {
        return !MoodClassifier.classify(List.of(t)).isEmpty();
    }

    private String joinGenres(List<String> tags) {
        return String.join(", ", tags);
    }

    private String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
