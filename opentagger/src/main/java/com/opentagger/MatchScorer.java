package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Note de ressemblance entre un candidat (un enregistrement et une de ses parutions) et ce que le fichier dit de lui-même.
 *
 * <p>Pourquoi (analyse du 2026-12-05, comparaison avec Picard et SongKong) : jusqu'ici OpenTagger choisissait un candidat
 * sans le comparer au fichier. La « note » d'un résultat MusicBrainz était la pertinence de la recherche (souvent 100 même
 * pour un mauvais titre), celle d'un résultat AcoustID valait toujours 100, et parmi les enregistrements qu'une même empreinte
 * désigne (original, live, remix… ou parfois un tout autre morceau) on prenait celui qui avait le plus de soumissions. La
 * parution, elle, se choisissait sur le statut officiel, les préférences et le nom d'album, sans regarder le nombre de pistes,
 * le numéro de piste ni l'année. Picard additionne plusieurs ressemblances pondérées (titre, artiste, durée, album, numéros,
 * année, préférences) et ignore celles que le fichier ne renseigne pas ; on fait de même ici.
 *
 * <p>Écrit de façon indépendante : la logique est décrite ici, les poids et les seuils sont les nôtres (Picard est sous GPL,
 * OpenTagger sous MIT — aucune ligne reprise).
 */
public final class MatchScorer {

    private MatchScorer() {}

    /** Ce que le fichier annonce (vide ou 0 = inconnu, la ressemblance correspondante est alors ignorée). */
    public record FileFacts(String title, String artist, String album, int durationSec,
                            int trackNo, int trackTotal, int discNo, int year) {
        public static final FileFacts NONE = new FileFacts("", "", "", 0, 0, 0, 0, 0);

        public FileFacts {
            title  = title  == null ? "" : title.trim();
            artist = artist == null ? "" : artist.trim();
            album  = album  == null ? "" : album.trim();
        }

        /** Le fichier dit-il QUEL morceau il est (titre ou artiste) ? Sinon seules la durée et les préférences départagent. */
        public boolean hasIdentity() { return !title.isBlank() || !artist.isBlank(); }
    }

    /** Une parution telle que la décrit une réponse MusicBrainz ou AcoustID (0 / vide = inconnu). */
    public record ReleaseFacts(String id, String title, String status, String country, List<String> formats,
                               String primaryType, List<String> secondaryTypes, int year,
                               int trackCount, int trackNo, int discNo) {}

    /** Préférences de l'utilisateur pour départager des parutions (pays, supports, types). */
    public record Prefs(String[] countries, String[] formats, Map<String, Double> typeScores) {
        public static final Prefs NONE = new Prefs(new String[0], new String[0], Map.of());

        public static Prefs fromConfig() {
            Config c = Config.get();
            return new Prefs(c.preferredCountries(), c.preferredFormats(), c.releaseTypeScores());
        }
    }

    // ── Poids ───────────────────────────────────────────────────────────────────────────────────────

    // Candidat complet (enregistrement + parution) : ce qui dit « c'est ce morceau » pèse le plus, puis la durée.
    static final double W_TITLE = 13, W_ARTIST = 4, W_LENGTH = 10;
    static final double W_ALBUM = 5, W_TRACK_NO = 4, W_TRACK_COUNT = 4, W_YEAR = 4, W_STATUS = 2, W_PREFS = 3;

    // Choix d'une parution pour UN enregistrement déjà choisi : l'album annoncé par le fichier ou le dossier d'abord
    // (comme avant : +300 pour le même nom d'album), puis le statut officiel, puis le reste.
    static final double R_ALBUM = 12, R_STATUS = 8, R_PREFS = 5, R_TRACK_COUNT = 4, R_TRACK_NO = 4, R_YEAR = 3;

    // ── Ressemblances élémentaires (0 = rien à voir, 1 = identique) ──────────────────────────────────

    private static final Pattern BRACKETS = Pattern.compile("\\s*[(\\[][^)\\]]*[)\\]]");
    private static final Pattern FEAT_TAIL = Pattern.compile("(?i)\\s+(feat\\.?|ft\\.?|featuring)\\s+.*$");
    private static final Pattern DASH_TAIL = Pattern.compile("\\s+-\\s+.*$");
    private static final Pattern ARTIST_JOIN = Pattern.compile(
            "(?i)\\s*(?:[(\\[]\\s*)?(?:\\bfeat\\.?|\\bft\\.?|\\bfeaturing\\b|\\bwith\\b|\\bvs\\.?|\\bx\\b|\\band\\b|&|,|/|;)\\s.*$");

    /** Titre principal : sans parenthèses ni crochets, sans « feat. … », sans « - version » final. */
    public static String coreTitle(String t) {
        if (t == null) return "";
        String s = BRACKETS.matcher(t).replaceAll(" ");
        s = FEAT_TAIL.matcher(s).replaceAll("");
        s = DASH_TAIL.matcher(s).replaceAll("");
        s = s.replaceAll("\\s{2,}", " ").trim();
        return s.isEmpty() ? t.trim() : s;
    }

    /** Artiste principal : avant « feat. », « & », « , », « x », « vs », « with », « and ». */
    public static String leadArtist(String a) {
        if (a == null) return "";
        String s = ARTIST_JOIN.matcher(a.trim()).replaceAll("").trim();
        return s.isEmpty() ? a.trim() : s;
    }

    private static double sim(String a, String b) {
        String na = AlbumMatcher.norm(a), nb = AlbumMatcher.norm(b);
        if (na.isEmpty() || nb.isEmpty()) return 0;
        if (na.equals(nb)) return 1;
        return TrackMatcher.titleSimilarity(na, nb);
    }

    /**
     * Même morceau ? Le titre principal suffit (« Titanium (feat. Sia) » = « Titanium ») : sert à ACCEPTER un candidat.
     * Le titre complet ne peut pas, à lui seul, faire passer un titre principal différent (vu en direct le 2026-12-05 :
     * « Wonderwall (Workout Version 148 BPM) » et « Gabriela (Workout Version 148 BPM) » se ressemblaient à 83 % par leur
     * seule mention de version) : il ne dépasse la ressemblance des titres principaux que de {@value #FULL_TITLE_MARGIN}.
     */
    public static double titleScore(String fileTitle, String candTitle) {
        double core = sim(coreTitle(fileTitle), coreTitle(candTitle));
        return Math.max(core, Math.min(sim(fileTitle, candTitle), core + FULL_TITLE_MARGIN));
    }

    static final double FULL_TITLE_MARGIN = 0.1;

    // ── Versions ──────────────────────────────────────────────────────────────────────────────────

    /** Mentions qui désignent un AUTRE enregistrement du même morceau, cherchées seulement entre parenthèses/crochets
     *  ou après « - » : « Live Forever » n'est pas une version live. */
    private static final Pattern VERSION_MARKER = Pattern.compile(
            "(?iU)\\b(karaok[eé]|instrumental|a ?cap+el+a|live|en direct|acoustic|acoustique|unplugged|demo|remix|rmx|"
            + "slowed|sped up|nightcore|workout|cover|reprise|mash-?up|bootleg|alternate|outtake)\\b");
    private static final Pattern BPM = Pattern.compile("(?i)\\b(\\d{2,3})\\s*bpm\\b");

    /** Ce qui, dans un titre, précise la version : parenthèses, crochets et « - … » final. */
    static String qualifiers(String t) {
        if (t == null) return "";
        StringBuilder sb = new StringBuilder();
        java.util.regex.Matcher m = BRACKETS.matcher(t);
        while (m.find()) sb.append(' ').append(m.group());
        java.util.regex.Matcher d = DASH_TAIL.matcher(BRACKETS.matcher(t).replaceAll(" "));
        if (d.find()) sb.append(' ').append(d.group());
        return sb.toString().trim();
    }

    static java.util.Set<String> versionMarkers(String t) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        java.util.regex.Matcher m = VERSION_MARKER.matcher(qualifiers(t));
        while (m.find()) {
            String w = m.group(1).toLowerCase(java.util.Locale.ROOT);
            if (w.startsWith("karaok")) w = "karaoke";
            else if (w.equals("rmx")) w = "remix";
            else if (w.equals("en direct")) w = "live";
            else if (w.equals("acoustique")) w = "acoustic";
            else if (w.contains("cap")) w = "acapella";
            else if (w.startsWith("mash")) w = "mashup";
            out.add(w);
        }
        return out;
    }

    static final double VERSION_CONFLICT = 0.75;

    /**
     * 1 si les deux titres désignent la même version ; {@value #VERSION_CONFLICT} si l'un est une version que l'autre
     * n'est pas (karaoké, live, remix, autre tempo…). Vu en direct le 2026-12-05 : « My Only Wish (This Year)
     * (Way 2 Nice Remix) » acceptée à 100 comme le karaoké, « Your Love (Workout Version 153 BPM) » comme la version
     * à 128 BPM — même titre principal, autre enregistrement.
     */
    public static double versionAgreement(String a, String b) {
        java.util.Set<String> ma = versionMarkers(a), mb = versionMarkers(b);
        if (!ma.equals(mb)) return VERSION_CONFLICT;
        java.util.regex.Matcher ba = BPM.matcher(qualifiers(a)), bb = BPM.matcher(qualifiers(b));
        if (ba.find() && bb.find() && Math.abs(Integer.parseInt(ba.group(1)) - Integer.parseInt(bb.group(1))) > 2)
            return VERSION_CONFLICT;
        // Deux remixes : celui de qui ? (« (Way 2 Nice Remix) » n'est pas « (Calvertron Remix) »)
        if (ma.contains("remix") && sim(qualifiers(a), qualifiers(b)) < 0.5) return VERSION_CONFLICT;
        return 1;
    }

    private static final Pattern TRAILING_FEATURING = Pattern.compile(
            "(?iU)\\s*\\(\\s*(feat\\.?|ft\\.?|featuring|with|duet with|avec|en duo avec)(?:\\s|(?<=\\.))[^)]*\\)\\s*$");
    /** « (Remastered 2024) », « (2011 Remaster) », « (Remastered Version) » : le même enregistrement, retravaillé. */
    private static final Pattern TRAILING_REMASTER = Pattern.compile(
            "(?iU)\\s*\\(\\s*(?:\\d{4}\\s+)?(?:digital(?:ly)?\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?(?:\\s+version)?\\s*\\)\\s*$");

    /**
     * Le titre sans le featuring ni la mention de remasterisation finale entre parenthèses (« Le coach (feat. Vincenzo) »
     * → « Le coach », « So Good, So Right (REMASTERED 2024) » → « So Good, So Right »), inchangé sinon.
     * Remplace un « retirer la dernière parenthèse » qui retirait aussi la VERSION : « Magic Carillon (Classic Rework) »
     * devenait « Magic Carillon », et la recherche MusicBrainz qui suivait prenait une autre version du morceau (vu en
     * direct le 2026-12-05 : la version « Also Playable Mono remix » proposée pour le « Classic Rework » qu'avaient
     * reconnu Shazam et le nom du fichier).
     */
    public static String withoutFeaturing(String title) {
        if (title == null) return "";
        String t = TRAILING_REMASTER.matcher(TRAILING_FEATURING.matcher(title).replaceFirst("")).replaceFirst("").trim();
        return t.isEmpty() ? title.trim() : t;
    }

    /** Pour CLASSER les versions d'un même morceau : le titre complet (« (live) », « (radio edit) ») passe devant. */
    static double titleRank(String fileTitle, String candTitle) {
        return Math.max(sim(fileTitle, candTitle), 0.9 * sim(coreTitle(fileTitle), coreTitle(candTitle)));
    }

    /** Même artiste ? L'artiste principal suffit (« David Guetta feat. Sia » = « David Guetta »). */
    public static double artistScore(String fileArtist, String candArtist) {
        return Math.max(sim(fileArtist, candArtist), sim(leadArtist(fileArtist), leadArtist(candArtist)));
    }

    /** 1 jusqu'à 3 s d'écart, puis décroît jusqu'à 0 à 30 s. */
    public static double lengthScore(int fileSec, int candSec) {
        int d = Math.abs(fileSec - candSec);
        if (d <= 3) return 1;
        if (d >= 30) return 0;
        return 1 - (d - 3) / 27.0;
    }

    /** Même album ? 1 = même nom, 0,9 = même nom à l'édition près (« (Deluxe) ») ou nom de dossier tronqué. */
    public static double albumScore(String hint, String releaseTitle) {
        String a = AlbumMatcher.norm(hint), b = AlbumMatcher.norm(releaseTitle);
        if (a.isEmpty() || b.isEmpty()) return 0;
        if (a.equals(b)) return 1;
        String ab = AlbumMatcher.norm(AlbumMatcher.withoutBrackets(hint)), bb = AlbumMatcher.norm(AlbumMatcher.withoutBrackets(releaseTitle));
        if (!ab.isEmpty() && ab.equals(bb)) return 0.9;
        String shorter = a.length() <= b.length() ? a : b, longer = shorter == a ? b : a;
        if (shorter.length() >= 12 && longer.startsWith(shorter)) return 0.9;
        double s = Math.max(TrackMatcher.titleSimilarity(a, b), ab.isEmpty() || bb.isEmpty() ? 0 : TrackMatcher.titleSimilarity(ab, bb));
        return Math.min(s, 0.85);
    }

    static double yearScore(int fileYear, int releaseYear) {
        if (releaseYear <= 0) return 0.3;
        int d = Math.abs(fileYear - releaseYear);
        return d == 0 ? 1 : d == 1 ? 0.8 : d <= 3 ? 0.5 : 0.1;
    }

    /** Le nombre de pistes du disque (TRACKTOTAL est par disque dans les tags) : égal = 1, proche = moins, éloigné = 0. */
    static double trackCountScore(int fileTotal, int releaseCount) {
        if (releaseCount <= 0) return 0.5;
        if (fileTotal == releaseCount) return 1;
        int d = Math.abs(fileTotal - releaseCount);
        return 0.7 * Math.max(0, 1 - d / (double) Math.max(3, fileTotal));
    }

    static double trackNoScore(int fileTrack, int fileDisc, ReleaseFacts r) {
        if (r.trackNo() <= 0) return 0.5;
        boolean discOk = fileDisc <= 0 || r.discNo() <= 0 || fileDisc == r.discNo();
        return fileTrack == r.trackNo() && discOk ? 1 : 0;
    }

    static double statusScore(String status) {
        if (status == null || status.isBlank()) return 0.5;
        return switch (status.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "official" -> 1;
            case "promotion" -> 0.6;
            case "bootleg" -> 0;
            default -> 0.4;
        };
    }

    static double preferenceScore(ReleaseFacts r, Prefs p) {
        if (p == null) p = Prefs.NONE;
        return ReleaseMatcher.combinePreferences(r.country(), p.countries(), r.formats() == null ? List.of() : r.formats(),
                p.formats(), r.primaryType(), r.secondaryTypes() == null ? List.of() : r.secondaryTypes(), p.typeScores());
    }

    // ── Notes composées ───────────────────────────────────────────────────────────────────────────────

    /** Le candidat est-il le morceau cherché (titre et artiste seulement) ? Sert de note d'acceptation, 0..1. */
    public static double identity(String queryTitle, String queryArtist, String title, String artist) {
        List<double[]> parts = new ArrayList<>(2);
        boolean hasTitle = queryTitle != null && !queryTitle.isBlank();
        if (hasTitle) parts.add(new double[]{ titleScore(queryTitle, title), W_TITLE });
        double artistSim = 1;
        if (queryArtist != null && !queryArtist.isBlank()) {
            artistSim = artistScore(queryArtist, artist);
            parts.add(new double[]{ artistSim, W_ARTIST });
        }
        double v = TrackMatcher.linearCombination(parts);
        // Un titre courant (« Light ») chez un autre artiste ne doit pas passer pour le morceau cherché (vu en direct le
        // 2026-12-05 : « Jake and the colors – Light » noté 86 pour « Laughing Colors – Light »).
        v *= Math.min(1, ARTIST_FLOOR + artistSim);
        return hasTitle ? v * versionAgreement(queryTitle, title) : v;
    }

    /** En dessous de 1 − ARTIST_FLOOR de ressemblance d'artiste, la note baisse d'autant. */
    static final double ARTIST_FLOOR = 0.3;

    /** Comme {@link #identity}, quand l'artiste est déjà garanti par la recherche elle-même (recherche exacte). */
    public static double identityArtistGiven(String queryTitle, String title) {
        if (queryTitle == null || queryTitle.isBlank()) return 1;
        return TrackMatcher.linearCombination(List.of(new double[]{ titleScore(queryTitle, title), W_TITLE }, new double[]{ 1, W_ARTIST }))
                * versionAgreement(queryTitle, title);
    }

    /**
     * Note d'une parution pour un enregistrement déjà choisi. Les ressemblances que le FICHIER ne renseigne pas sont omises
     * (même jeu de critères pour toutes les parutions comparées) ; une donnée manquante côté parution vaut une note neutre.
     */
    public static double releaseChoice(FileFacts f, String albumHint, ReleaseFacts r, Prefs p) {
        if (f == null) f = FileFacts.NONE;
        List<double[]> parts = new ArrayList<>(6);
        if (albumHint != null && !albumHint.isBlank()) parts.add(new double[]{ albumScore(albumHint, r.title()), R_ALBUM });
        parts.add(new double[]{ statusScore(r.status()), R_STATUS });
        parts.add(new double[]{ preferenceScore(r, p), R_PREFS });
        if (f.trackTotal() > 0) parts.add(new double[]{ trackCountScore(f.trackTotal(), r.trackCount()), R_TRACK_COUNT });
        if (f.trackNo() > 0) parts.add(new double[]{ trackNoScore(f.trackNo(), f.discNo(), r), R_TRACK_NO });
        if (f.year() > 0) parts.add(new double[]{ yearScore(f.year(), r.year()), R_YEAR });
        return TrackMatcher.linearCombination(parts);
    }

    /**
     * Note d'un candidat complet (enregistrement + parution, {@code r} peut être {@code null}) par rapport au fichier.
     * Sert à CLASSER : les enregistrements d'une empreinte AcoustID, ou les résultats d'une recherche MusicBrainz.
     */
    public static double pairFit(FileFacts f, String title, String artist, int lengthSec, String albumHint, ReleaseFacts r, Prefs p) {
        if (f == null) f = FileFacts.NONE;
        List<double[]> parts = new ArrayList<>(10);
        if (!f.title().isBlank()) parts.add(new double[]{ titleRank(f.title(), title), W_TITLE });
        if (!f.artist().isBlank()) parts.add(new double[]{ artistScore(f.artist(), artist), W_ARTIST });
        // Durée inconnue du candidat : « rien ne la confirme », pas « parfait ». L'omettre (comme Picard) laissait gagner une
        // version sans durée contre celle qui colle au fichier — vu en direct (2026-12-05) : « Demons (a cappella) », sans
        // durée, choisi contre « Demons » 248 s pour un fichier de 250 s.
        if (f.durationSec() > 0) parts.add(new double[]{ lengthSec > 0 ? lengthScore(f.durationSec(), lengthSec) : UNKNOWN_LENGTH, W_LENGTH });
        if (r != null) {
            if (albumHint != null && !albumHint.isBlank()) parts.add(new double[]{ albumScore(albumHint, r.title()), W_ALBUM });
            if (f.trackNo() > 0) parts.add(new double[]{ trackNoScore(f.trackNo(), f.discNo(), r), W_TRACK_NO });
            if (f.trackTotal() > 0) parts.add(new double[]{ trackCountScore(f.trackTotal(), r.trackCount()), W_TRACK_COUNT });
            if (f.year() > 0) parts.add(new double[]{ yearScore(f.year(), r.year()), W_YEAR });
            parts.add(new double[]{ statusScore(r.status()), W_STATUS });
            parts.add(new double[]{ preferenceScore(r, p), W_PREFS });
        }
        double fit = TrackMatcher.linearCombination(parts);
        // Autre version (a cappella, karaoké, live, instrumental…) que celle que le fichier annonce : même règle qu'identity().
        return f.title().isBlank() ? fit : fit * versionAgreement(f.title(), title);
    }

    /** Note de durée d'un candidat qui n'en a pas. */
    static final double UNKNOWN_LENGTH = 0.5;

    // ── Lecture des réponses ──────────────────────────────────────────────────────────────────────────

    /** Parution d'une réponse MusicBrainz (recherche d'enregistrement, ou lookup avec inc=releases+media). */
    public static ReleaseFacts fromMbRelease(JsonNode rel) {
        List<String> formats = new ArrayList<>();
        int trackCount = 0, trackNo = 0, discNo = 0;
        for (JsonNode m : rel.path("media")) {
            String fmt = JsonText.of(m.path("format"), "").trim();
            if (!fmt.isBlank()) formats.add(fmt);
            if (trackCount == 0) trackCount = m.path("track-count").asInt(0);
            JsonNode tracks = m.path("track").isArray() && !m.path("track").isEmpty() ? m.path("track") : m.path("tracks");
            if (trackNo == 0 && tracks.isArray() && !tracks.isEmpty()) {
                JsonNode t = tracks.get(0);
                trackNo = t.path("position").asInt(0);
                if (trackNo == 0 && m.has("track-offset")) trackNo = m.path("track-offset").asInt(-1) + 1;
                if (trackNo == 0) trackNo = parsePositiveInt(JsonText.of(t.path("number"), ""));
                discNo = m.path("position").asInt(0);
            }
        }
        if (trackCount == 0) trackCount = rel.path("track-count").asInt(0);
        JsonNode rg = rel.path("release-group");
        List<String> secondary = new ArrayList<>();
        for (JsonNode s : rg.path("secondary-types")) secondary.add(s.asText());
        return new ReleaseFacts(JsonText.of(rel.path("id"), "").trim(), JsonText.of(rel.path("title"), "").trim(),
                JsonText.of(rel.path("status"), "").trim(), JsonText.of(rel.path("country"), "").trim(), formats,
                JsonText.of(rg.path("primary-type"), "").trim(), secondary, yearOf(JsonText.of(rel.path("date"), "")),
                trackCount, trackNo, discNo);
    }

    /** Parution d'une réponse AcoustID (meta=releasegroups+releases+tracks) : {@code rg} est son groupe de parutions. */
    public static ReleaseFacts fromAcoustIdRelease(JsonNode rg, JsonNode rel) {
        List<String> formats = new ArrayList<>();
        int trackCount = 0, trackNo = 0, discNo = 0;
        for (JsonNode m : rel.path("mediums")) {
            String fmt = JsonText.of(m.path("format"), "").trim();
            if (!fmt.isBlank()) formats.add(fmt);
            JsonNode tracks = m.path("tracks");
            if (trackNo == 0 && tracks.isArray() && !tracks.isEmpty()) {
                trackNo = tracks.get(0).path("position").asInt(0);
                discNo = m.path("position").asInt(0);
                trackCount = m.path("track_count").asInt(0);
            }
        }
        if (trackCount == 0) trackCount = rel.path("track_count").asInt(0);
        List<String> secondary = new ArrayList<>();
        for (JsonNode s : rg.path("secondarytypes")) secondary.add(s.asText());
        String title = JsonText.of(rel.path("title"), "").trim();
        if (title.isBlank()) title = JsonText.of(rg.path("title"), "").trim();   // AcoustID n'écrit le titre que s'il diffère du groupe
        return new ReleaseFacts(JsonText.of(rel.path("id"), "").trim(), title, "", JsonText.of(rel.path("country"), "").trim(),
                formats, JsonText.of(rg.path("type"), "").trim(), secondary, rel.path("date").path("year").asInt(0),
                trackCount, trackNo, discNo);
    }

    static int yearOf(String date) {
        if (date == null || date.length() < 4) return 0;
        return parsePositiveInt(date.substring(0, 4));
    }

    static int parsePositiveInt(String s) {
        if (s == null) return 0;
        String d = s.trim();
        if (d.isEmpty() || !d.chars().allMatch(Character::isDigit) || d.length() > 6) return 0;
        return Integer.parseInt(d);
    }
}
