package com.opentagger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Vote par dossier d'après les EMPREINTES — idée de SongKong (observée dans ses journaux, 2026-12-05), écrite ici de façon
 * indépendante.
 *
 * <p>{@link AlbumFirst} reconnaît un album par son NOM : quand le nom des tags ou du dossier est faux, absent, ou que
 * MusicBrainz l'écrit autrement, rien n'est décidé et chaque piste part seule — chacune peut alors atterrir sur une parution
 * différente (single, compilation, best of…) et l'album s'éparpille. Ici, chaque fichier du dossier dit, par son empreinte
 * AcoustID, sur quelles parutions figure son enregistrement. La parution qui rassemble PLUS DE LA MOITIÉ des fichiers du
 * dossier est retenue (règle constatée chez SongKong), puis chaque fichier y reçoit SA piste :
 * <ul>
 *   <li>une piste dont l'enregistrement est l'un de ceux que l'empreinte du fichier désigne ;</li>
 *   <li>dont le titre ressemble à celui qu'AcoustID donne pour cet enregistrement (un identifiant MusicBrainz fusionné ou
 *       mal relié ne suffit pas) ;</li>
 *   <li>à ±10 s de la durée du fichier (la tolérance de SongKong ; au-delà, ce n'est pas la même version) ;</li>
 *   <li>que le titre du fichier ne désigne pas une AUTRE piste de la même parution ({@link #nameNamesAnotherTrack}).</li>
 * </ul>
 * La parution doit encore expliquer plus de la moitié du dossier APRÈS ce contrôle ; les fichiers sans piste suivent la
 * recherche chanson par chanson.
 */
public final class AlbumVote {

    private AlbumVote() {}

    /**
     * Un fichier du dossier et ce que son empreinte désigne ({@code hits == null} : pas d'empreinte, ne vote pas) ;
     * {@code title} = le titre que porte le fichier (tags), ou {@code null}.
     */
    public record FileFp(String id, int durationSec, int trackNo, int discNo, List<AcoustIdClient.ReleaseHit> hits, String title) {
        public FileFp(String id, int durationSec, int trackNo, int discNo, List<AcoustIdClient.ReleaseHit> hits) {
            this(id, durationSec, trackNo, discNo, hits, null);
        }
    }

    /** Une parution et le nombre de fichiers différents qui la désignent. */
    public record Tally(String releaseId, String title, int files, int trackCount) {}

    /** Confiance AcoustID minimale d'un résultat pour qu'il vote. */
    public static final double MIN_SCORE = 0.7;
    /** Dossiers plus grands : pas de vote (une empreinte par fichier, avant toute identification). */
    public static final int MAX_FILES = 40;
    /** Parutions lues au plus (chacune coûte ~1 s de quota MusicBrainz). */
    static final int MAX_LOOKUPS = 3;
    static final int DURATION_TOLERANCE_SEC = 10;
    static final double TITLE_AGREEMENT = 0.6;

    /** Plus de la moitié du dossier, et au moins {@link AlbumFirst#MIN_FILES} fichiers. */
    static int needed(int groupSize) {
        return Math.max(AlbumFirst.MIN_FILES, groupSize / 2 + 1);
    }

    /**
     * Parutions désignées par plus de la moitié du dossier, les plus votées d'abord ; à égalité, le nombre de pistes le plus
     * proche du dossier (l'édition d'origine plutôt que la « Deluxe »), puis le nom d'album annoncé.
     */
    public static List<Tally> tally(List<FileFp> files, int groupSize, String albumHint) {
        Map<String, Set<String>> voters = new LinkedHashMap<>();
        Map<String, AcoustIdClient.ReleaseHit> sample = new HashMap<>();
        for (FileFp f : files) {
            if (f.hits() == null) continue;
            for (AcoustIdClient.ReleaseHit h : f.hits()) {
                voters.computeIfAbsent(h.releaseId(), k -> new HashSet<>()).add(f.id());
                sample.putIfAbsent(h.releaseId(), h);
            }
        }
        int need = needed(groupSize);
        List<Tally> out = new ArrayList<>();
        for (var e : voters.entrySet()) {
            if (e.getValue().size() < need) continue;
            AcoustIdClient.ReleaseHit h = sample.get(e.getKey());
            out.add(new Tally(e.getKey(), h.releaseTitle(), e.getValue().size(), h.trackCount()));
        }
        out.sort(Comparator.comparingInt((Tally t) -> -t.files())
                .thenComparingInt(t -> t.trackCount() <= 0 ? Integer.MAX_VALUE : Math.abs(t.trackCount() - groupSize))
                .thenComparingDouble(t -> -MatchScorer.albumScore(albumHint, t.title())));
        return out;
    }

    /** Peut-on encore atteindre la majorité ? Sert à arrêter tôt les empreintes d'un dossier dont les fichiers divergent. */
    public static boolean canStillWin(List<FileFp> done, int groupSize) {
        Map<String, Integer> votes = new HashMap<>();
        int best = 0;
        for (FileFp f : done) {
            if (f.hits() == null) continue;
            Set<String> mine = new HashSet<>();
            for (AcoustIdClient.ReleaseHit h : f.hits()) mine.add(h.releaseId());
            for (String r : mine) best = Math.max(best, votes.merge(r, 1, Integer::sum));
        }
        int remaining = groupSize - done.size();
        return best + remaining >= needed(groupSize);
    }

    /**
     * La piste de chaque fichier sur cette parution (voir la Javadoc de la classe). Chaque piste ne sert qu'une fois : en cas
     * de concurrence (deux copies du même morceau), la durée la plus proche l'emporte, puis le numéro de piste annoncé.
     */
    public static Map<String, MusicBrainzClient.ReleaseTrack> assign(List<FileFp> files, MusicBrainzClient.ReleaseTracklist tl) {
        record Pair(FileFp file, MusicBrainzClient.ReleaseTrack track, int gap, boolean numberAgrees) {}
        List<Pair> pairs = new ArrayList<>();
        for (FileFp f : files) {
            if (f.hits() == null || f.hits().isEmpty()) continue;
            Map<String, String> titleByRecording = new HashMap<>();
            for (AcoustIdClient.ReleaseHit h : f.hits()) titleByRecording.putIfAbsent(h.recordingId().toLowerCase(java.util.Locale.ROOT), h.recordingTitle());
            for (MusicBrainzClient.ReleaseTrack t : tl.tracks()) {
                String rec = t.recordingMbid() == null ? "" : t.recordingMbid().toLowerCase(java.util.Locale.ROOT);
                if (!titleByRecording.containsKey(rec)) continue;
                String fpTitle = titleByRecording.get(rec);
                if (fpTitle != null && !fpTitle.isBlank() && t.title() != null && !t.title().isBlank()
                        && MatchScorer.titleScore(fpTitle, t.title()) < TITLE_AGREEMENT) continue;
                if (nameNamesAnotherTrack(f.title(), t, tl.tracks())) continue;
                int len = t.lengthMs() / 1000;
                int gap = f.durationSec() > 0 && len > 0 ? Math.abs(f.durationSec() - len) : 0;
                if (gap > DURATION_TOLERANCE_SEC) continue;
                boolean numberAgrees = f.trackNo() > 0 && f.trackNo() == t.trackNo()
                        && (f.discNo() <= 0 || t.disc() <= 0 || f.discNo() == t.disc());
                pairs.add(new Pair(f, t, gap, numberAgrees));
            }
        }
        pairs.sort(Comparator.comparingInt(Pair::gap).thenComparing(p -> !p.numberAgrees()));
        Map<String, MusicBrainzClient.ReleaseTrack> out = new LinkedHashMap<>();
        Set<MusicBrainzClient.ReleaseTrack> used = new HashSet<>();
        for (Pair p : pairs) {
            if (out.containsKey(p.file().id()) || used.contains(p.track())) continue;
            out.put(p.file().id(), p.track());
            used.add(p.track());
        }
        return out;
    }

    /**
     * Le titre du fichier désigne nettement une AUTRE piste de cette même parution que {@code t}. Ce n'est plus un nom faux ou
     * absent (ce pour quoi le vote existe) mais une contradiction : le vote ne tranche pas, le fichier suit la recherche
     * chanson par chanson, où Shazam départage l'empreinte et le nom. Vu le 2026-12-06 : « De Palmas – 08 – La plaine »
     * (292 s), empreinte reliée à « Donneurs de leçons » (291 s) de la même parution, Shazam entendant « La plaine » à trois
     * endroits — et de même « Johnny and Joe » donné « Laisse‐moi te dire », « Mary Jane » donné « La Seule qui sait ».
     */
    static boolean nameNamesAnotherTrack(String fileTitle, MusicBrainzClient.ReleaseTrack t, List<MusicBrainzClient.ReleaseTrack> tracks) {
        if (!AlbumFirst.usableTitle(fileTitle) || t.title() == null || t.title().isBlank()) return false;
        if (sameTitle(fileTitle, t.title())) return false;
        for (MusicBrainzClient.ReleaseTrack u : tracks) {
            if (u == t || u.title() == null || u.title().isBlank()) continue;
            if (sameTitle(fileTitle, u.title())) return true;
        }
        return false;
    }

    /** « Johnny and Joe » = « Johnny & Joe » : la ressemblance des titres, « & » lu comme « and » / « et ». */
    private static boolean sameTitle(String a, String b) {
        return AlbumMatcher.titleSimilarity(a, b) >= AlbumFirst.TITLE_EVIDENCE_SIMILARITY
                || AlbumMatcher.titleSimilarity(ampersand(a), ampersand(b)) >= AlbumFirst.TITLE_EVIDENCE_SIMILARITY;
    }

    private static final java.util.regex.Pattern AND_WORD = java.util.regex.Pattern.compile("(?i)\\s+(?:and|et|und)\\s+");

    private static String ampersand(String s) {
        return AND_WORD.matcher(s.replace("&", " & ")).replaceAll(" & ").replaceAll("\\s+", " ").trim();
    }

    /**
     * Le vote complet : décompte, puis au plus {@link #MAX_LOOKUPS} parutions lues, la première qui explique encore plus de
     * la moitié du dossier une fois chaque piste vérifiée est retenue ; {@code null} sinon.
     */
    public static AlbumFirst.Decision decide(List<FileFp> files, int groupSize, String albumHint, AlbumFirst.Lookup lk) throws Exception {
        int need = needed(groupSize);
        int lookups = 0;
        for (Tally t : tally(files, groupSize, albumHint)) {
            if (lookups++ >= MAX_LOOKUPS) break;
            MusicBrainzClient.ReleaseTracklist tl = lk.lookupRelease(t.releaseId());
            if (tl == null || tl.tracks() == null || tl.tracks().isEmpty()) continue;
            Map<String, MusicBrainzClient.ReleaseTrack> byFile = assign(files, tl);
            if (byFile.size() >= need) return new AlbumFirst.Decision(tl, byFile);
        }
        return null;
    }
}
