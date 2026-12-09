package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Télécharge les pochettes depuis l'API publique de Deezer — recherche par texte (artiste +
 * album), aucune clé API requise (contrairement à FanArt.tv/Discogs). Dernier recours dans la
 * cascade {@code TagEnrichment.resolveCover} : sert surtout les fichiers sans MBID exploitable
 * (pas de match MusicBrainz confirmé — ex. identification SongRec/AudD/texte seule), pour lesquels
 * CAA et FanArt.tv ne peuvent structurellement rien renvoyer faute de releaseMbid/releaseGroupMbid/
 * artistMbid.
 */
public class DeezerClient {

    private static final String SEARCH_URL = "https://api.deezer.com/search/album";

    private static final HttpClient http = HttpTimeouts.client();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Portrait de l'artiste (API publique, SANS clé) : dernier recours quand ni FanArt.tv (clé requise, MBID requis) ni
     * Discogs n'ont rien. Ne retient le résultat que si le nom de l'artiste trouvé est identique (casse ignorée) :
     * jamais la photo d'un autre artiste sur une recherche texte ambiguë.
     */
    public Path downloadArtistPhoto(TagInfo info, MetadataCache cache) throws Exception {
        if (info.artist == null || info.artist.isBlank()) return null;
        String name = info.artist.trim();
        String cacheKey = "deezer:artist:" + name.toLowerCase();
        String cachedJson = cache.getLookup(cacheKey);
        JsonNode json;
        if (cachedJson != null) {
            json = mapper.readTree(cachedJson);
        } else {
            String url = "https://api.deezer.com/search/artist?q=" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8) + "&limit=5";
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url))
                    .header("User-Agent", Config.get().userAgent()).timeout(HttpTimeouts.apiCall()).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return null;
            cache.putLookup(cacheKey, response.body());
            json = mapper.readTree(response.body());
        }
        JsonNode data = json.path("data");
        if (!data.isArray()) return null;
        for (JsonNode a : data) {
            if (!name.equalsIgnoreCase(JsonText.of(a.path("name"), "").trim())) continue;
            String pic = JsonText.of(a.path("picture_xl"), null);
            if (pic == null || pic.isBlank()) pic = JsonText.of(a.path("picture_big"), null);
            // Deezer renvoie une image générique grise quand il n'a pas de portrait : l'URL contient un hash vide.
            if (pic == null || pic.isBlank() || pic.contains("/images/artist//")) return null;
            return ImageDownloader.downloadToTempFile(pic, cache);
        }
        return null;
    }

    /**
     * Cherche l'album par "artiste titre" (recherche texte simple Deezer — la syntaxe avancée
     * artist:"..." album:"..." s'est révélée peu fiable en test manuel) et retourne sa pochette la
     * plus grande disponible. Vérifie que l'artiste du premier résultat correspond (insensible à la
     * casse) avant de télécharger, pour éviter de coller une pochette hors-sujet sur un match texte
     * ambigu.
     */
    public Path downloadCover(TagInfo info, MetadataCache cache) throws Exception {
        if (info.artist.isBlank() || info.album.isBlank()) return null;

        String query = info.artist + " " + info.album;
        String cacheKey = "deezer:album:" + query;
        String cachedJson = cache.getLookup(cacheKey);
        JsonNode json;
        if (cachedJson != null) {
            json = mapper.readTree(cachedJson);
        } else {
            String url = SEARCH_URL + "?q=" + java.net.URLEncoder.encode(query, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", Config.get().userAgent())
                    .timeout(HttpTimeouts.apiCall())
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return null;
            cache.putLookup(cacheKey, response.body());
            json = mapper.readTree(response.body());
        }

        JsonNode data = json.path("data");
        if (!data.isArray() || data.isEmpty()) return null;
        JsonNode first = data.get(0);

        String foundArtist = JsonText.of(first.path("artist").path("name"), "");
        if (!foundArtist.equalsIgnoreCase(info.artist.trim())) return null;

        String coverUrl = JsonText.of(first.path("cover_xl"), null);
        if (coverUrl == null || coverUrl.isBlank()) coverUrl = JsonText.of(first.path("cover_big"), null);
        return ImageDownloader.downloadToTempFile(coverUrl, cache);
    }

    // ── Informations pour la Passe complète (2026-12-07) ─────────────────────
    //
    // Même API publique sans clé. Ne sert qu'à COMPLÉTER des champs vides (label, code-barres, date,
    // ISRC, BPM, genre en dernier recours) d'un fichier déjà identifié — jamais à l'identifier : une
    // recherche par le texte a les mêmes pièges que toutes les autres (voir SameSong). D'où trois
    // verrous : même artiste ET même titre (SameSong), même durée à ±3 s (sinon c'est une autre
    // version — « Radio Edit » et « Extended Mix » ont le même titre de base), et les champs de
    // l'ALBUM (label, code-barres, date, genre) seulement si l'album Deezer porte exactement le même
    // nom que celui du fichier : le même morceau existe aussi sur des compilations, des rééditions…

    private static final String API = "https://api.deezer.com";
    /** Quota documenté par Deezer : 50 requêtes / 5 s par IP. On reste sous 10/s. */
    private static final long MIN_GAP_MS = 110;
    private static final java.util.concurrent.atomic.AtomicLong LAST_CALL = new java.util.concurrent.atomic.AtomicLong();
    static final int MAX_LENGTH_GAP_SEC = 3;

    /** Le morceau retenu (fiche complète si on l'a demandée) et la fiche de son album (null si l'album
     *  n'est pas celui du fichier ou si aucun champ d'album ne manque). {@code how} : « ISRC » ou « recherche ». */
    public record Found(JsonNode track, JsonNode album, String how) {}

    /**
     * Cherche le morceau du fichier sur Deezer : par ISRC d'abord (exact), sinon par artiste + titre.
     * @param fileSec durée du fichier en secondes (0 = inconnue : seule la voie ISRC reste possible)
     * @return {@code null} si aucun résultat ne passe les verrous
     */
    public Found find(TagInfo ti, int fileSec, MetadataCache cache) throws Exception {
        JsonNode pick = null;
        String how = "";
        if (!blank(ti.isrc)) {
            JsonNode t = get("/track/isrc:" + enc(ti.isrc.trim()), cache);
            if (t != null && t.has("id") && acceptable(t, ti, fileSec)) { pick = t; how = "ISRC"; }
        }
        boolean albumOk = pick != null && sameAlbum(ti.album, albumTitle(pick));
        if (!albumOk && fileSec > 0 && SameSong.verifiable(ti.artist, ti.title)) {
            // La recherche guidée (artist:"…" track:"…") ne rend rien dès que le titre Deezer diffère
            // d'un signe : 10 401 fichiers sur ~13 800 sans réponse sûre le 2026-12-09, dont « The Last
            // Farewell » d'Elvis, à 1 s près, que la recherche simple trouve. Recherche simple en second,
            // seulement si la première n'a pas trouvé le morceau sur l'album du fichier ; les verrous
            // (SameSong, durée, nom d'album) restent les mêmes.
            String guided = "artist:\"" + ti.artist.replace("\"", " ") + "\" track:\"" + ti.title.replace("\"", " ") + "\"";
            String plain = (ti.artist + " " + ti.title).replace("\"", " ");
            for (String q : List.of(guided, plain)) {
                JsonNode res = get("/search/track?q=" + enc(q) + "&limit=25", cache);
                List<JsonNode> list = new ArrayList<>();
                if (res != null) res.path("data").forEach(list::add);
                JsonNode best = pickTrack(list, ti, fileSec);
                if (best != null && (pick == null
                        || (!sameAlbum(ti.album, albumTitle(pick)) && sameAlbum(ti.album, albumTitle(best))))) {
                    pick = best; how = "recherche";
                }
                if (pick != null && sameAlbum(ti.album, albumTitle(pick))) break;
            }
        }
        if (pick == null) return null;

        JsonNode track = pick;
        // Les résultats de recherche portent l'ISRC mais jamais le BPM : fiche complète si l'un des deux manque.
        if ((blank(ti.isrc) && !pick.has("isrc")) || (blank(ti.bpm) && !pick.has("bpm"))) {
            JsonNode full = get("/track/" + pick.path("id").asLong(), cache);
            if (full != null && full.has("id")) track = full;
        }
        JsonNode album = null;
        boolean albumFieldsMissing = blank(ti.label) || blank(ti.barcode) || blank(ti.year) || blank(ti.date) || blank(ti.genre);
        if (albumFieldsMissing && sameAlbum(ti.album, albumTitle(track))) {
            JsonNode a = get("/album/" + track.path("album").path("id").asLong(), cache);
            if (a != null && a.has("id")) album = a;
        }
        return new Found(track, album, how);
    }

    /** Même artiste, même titre (SameSong) et, si la durée du fichier est connue, même durée à ±3 s. */
    static boolean acceptable(JsonNode t, TagInfo ti, int fileSec) {
        if (!SameSong.matches(ti.artist, ti.title, JsonText.of(t.path("artist").path("name"), ""),
                JsonText.of(t.path("title"), ""))) return false;
        int sec = t.path("duration").asInt(0);
        return fileSec <= 0 || (sec > 0 && Math.abs(sec - fileSec) <= MAX_LENGTH_GAP_SEC);
    }

    /** Parmi les résultats d'une recherche : le premier acceptable sur le même album que le fichier,
     *  sinon le premier acceptable (Deezer les classe par popularité). Durée du fichier obligatoire. */
    static JsonNode pickTrack(List<JsonNode> results, TagInfo ti, int fileSec) {
        if (fileSec <= 0) return null;
        JsonNode first = null;
        for (JsonNode t : results) {
            if (!acceptable(t, ti, fileSec)) continue;
            if (sameAlbum(ti.album, albumTitle(t))) return t;
            if (first == null) first = t;
        }
        return first;
    }

    static String albumTitle(JsonNode track) { return JsonText.of(track.path("album").path("title"), ""); }

    /** Même nom d'album, à la casse, aux accents et à la ponctuation près — « Cheese » ≠ « Cheese (Deluxe) » :
     *  une autre édition a un autre code-barres et souvent une autre date. */
    static boolean sameAlbum(String a, String b) {
        if (blank(a) || blank(b)) return false;
        return normAlbum(a).equals(normAlbum(b));
    }

    private static String normAlbum(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    /**
     * Recopie dans {@code ti} ce que Deezer sait, seulement dans les champs vides.
     * @param album fiche de l'album ({@code null} = album différent ou inutile : champs d'album non touchés)
     * @return les noms des champs remplis
     */
    public static List<String> fill(TagInfo ti, JsonNode track, JsonNode album) {
        List<String> filled = new ArrayList<>();
        String isrc = JsonText.of(track.path("isrc"), "").trim();
        if (blank(ti.isrc) && !isrc.isEmpty()) { ti.isrc = isrc; filled.add("isrc"); }
        double bpm = track.path("bpm").asDouble(0);          // 0 = inconnu chez Deezer
        if (blank(ti.bpm) && bpm >= 40 && bpm <= 250) { ti.bpm = String.valueOf(Math.round(bpm)); filled.add("bpm"); }
        if (album == null) return filled;

        String label = JsonText.of(album.path("label"), "").trim();
        if (blank(ti.label) && !label.isEmpty()) { ti.label = label; filled.add("label"); }
        String upc = JsonText.of(album.path("upc"), "").trim();
        if (blank(ti.barcode) && upc.matches("\\d{8,14}")) { ti.barcode = upc; filled.add("barcode"); }
        String date = JsonText.of(album.path("release_date"), "").trim();
        if (date.matches("(19|20)\\d\\d-\\d\\d-\\d\\d") && !date.endsWith("-00-00")) {
            if (blank(ti.year)) {
                ti.setYearFromRaw(date);
                filled.add("year");
                if (!blank(ti.date)) filled.add("date");
            } else if (blank(ti.date) && date.startsWith(ti.year.trim())) {
                ti.date = date;             // même année que le fichier : on ne fait qu'ajouter le jour
                filled.add("date");
            }
        }
        if (blank(ti.genre)) {
            List<GenreFilter.Candidate> names = new ArrayList<>();
            album.path("genres").path("data").forEach(g -> names.add(new GenreFilter.Candidate(JsonText.of(g.path("name"), ""))));
            String genre = String.join(", ", GenreFilter.filter(names, Config.get().genreMaxCount()));
            if (!genre.isBlank()) { ti.genre = genre; filled.add("genre"); }
        }
        return filled;
    }

    /** GET sur l'API, mis en cache (réponses « no data » comprises), quota respecté. Une erreur « quota »
     *  (code 4) attend 5 s et réessaie une fois. @return null si HTTP ≠ 200 */
    private JsonNode get(String path, MetadataCache cache) throws Exception {
        String key = "deezer:api:" + path;
        String cached = cache == null ? null : cache.getLookup(key);
        if (cached != null) return mapper.readTree(cached);
        for (int attempt = 0; attempt < 2; attempt++) {
            pace();
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(API + path))
                    .header("User-Agent", Config.get().userAgent()).timeout(HttpTimeouts.apiCall()).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new java.io.IOException("Deezer HTTP " + response.statusCode());
            JsonNode json = mapper.readTree(response.body());
            int code = json.path("error").path("code").asInt(0);
            if (code == 4 && attempt == 0) { Thread.sleep(5000); continue; }      // quota dépassé
            if (code != 0 && code != 800)                                           // 800 = « no data »
                throw new java.io.IOException("Deezer erreur " + code + " : " + JsonText.of(json.path("error").path("message"), ""));
            if (cache != null) cache.putLookup(key, response.body());
            return json;
        }
        throw new java.io.IOException("Deezer : quota dépassé");
    }

    private static void pace() throws InterruptedException {
        while (true) {
            long last = LAST_CALL.get(), now = System.currentTimeMillis();
            long wait = last + MIN_GAP_MS - now;
            if (wait <= 0) { if (LAST_CALL.compareAndSet(last, now)) return; }
            else Thread.sleep(wait);
        }
    }

    private static String enc(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
