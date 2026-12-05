package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Remet la casse exacte de MusicBrainz sur les titres, artistes et albums abîmés par l'ancienne capitalisation
 * automatique (avant le 2026-12-05, voir {@link TitleCaseFixer}) : « (avicii Vocal Edit) », « Dj Snake »,
 * « Dans les Yeux D'émilie ».
 *
 * Ne change QUE la casse : la valeur actuelle et celle de MusicBrainz doivent être identiques lettre à lettre une fois
 * la casse ignorée (apostrophes, guillemets et tirets de formes différentes comptent comme égaux, et la forme actuelle
 * est gardée). Toute autre différence — un script utilisateur, une translittération, une saisie à la main — et la
 * valeur n'est pas touchée.
 */
public final class CaseRepair {

    private CaseRepair() {}

    /** Les quatre champs que l'ancienne capitalisation modifiait. */
    public record Fields(String title, String artist, String album, String albumArtist) {}

    /**
     * La valeur actuelle avec la casse de {@code ref}, ou {@code null} s'il n'y a rien à changer ou si les deux
     * diffèrent autrement que par la casse.
     */
    public static String transferCase(String cur, String ref) {
        if (cur == null || ref == null || cur.isEmpty() || cur.length() != ref.length() || cur.equals(ref)) return null;
        StringBuilder b = new StringBuilder(cur.length());
        boolean changed = false;
        for (int i = 0; i < cur.length(); i++) {
            char c = cur.charAt(i), r = ref.charAt(i);
            if (c == r || sameMark(c, r)) { b.append(c); continue; }
            if (Character.toLowerCase(c) == Character.toLowerCase(r) || Character.toUpperCase(c) == Character.toUpperCase(r)) {
                b.append(r);
                changed = true;
                continue;
            }
            return null;
        }
        return changed ? b.toString() : null;
    }

    private static final String APOSTROPHES = "'’‘ʼ`´";
    private static final String QUOTES = "\"“”„«»";
    private static final String DASHES = "-‐‑‒–—";

    private static boolean sameMark(char a, char b) {
        return (APOSTROPHES.indexOf(a) >= 0 && APOSTROPHES.indexOf(b) >= 0)
                || (QUOTES.indexOf(a) >= 0 && QUOTES.indexOf(b) >= 0)
                || (DASHES.indexOf(a) >= 0 && DASHES.indexOf(b) >= 0);
    }

    /** Premier candidat MusicBrainz dont on peut reprendre la casse, sinon {@code null}. */
    static String fromAny(String cur, List<String> refs) {
        for (String r : refs) {
            String t = transferCase(cur, r);
            if (t != null) return t;
        }
        return null;
    }

    /**
     * Les champs corrigés d'après une réponse MusicBrainz « release » (inc=recordings+artist-credits), ou {@code null}
     * si la piste n'y est pas ou si rien ne change. Un champ inchangé vaut {@code null} dans le résultat.
     */
    public static Fields repair(JsonNode release, String releaseTrackMbid, String recordingMbid, Fields cur) {
        if (release == null || cur == null) return null;
        JsonNode track = findTrack(release, releaseTrackMbid, recordingMbid);
        List<String> titles = new ArrayList<>(), artists = new ArrayList<>();
        if (track != null) {
            add(titles, track.path("title").asText(""));
            add(titles, track.path("recording").path("title").asText(""));
            addCredits(artists, track.path("artist-credit"));
            addCredits(artists, track.path("recording").path("artist-credit"));
        }
        List<String> albums = new ArrayList<>(), albumArtists = new ArrayList<>();
        add(albums, release.path("title").asText(""));
        addCredits(albumArtists, release.path("artist-credit"));

        String t = track == null ? null : fromAny(cur.title(), titles);
        String a = track == null ? null : fromAny(cur.artist(), artists);
        String al = fromAny(cur.album(), albums);
        String aa = fromAny(cur.albumArtist(), albumArtists);
        if (t == null && a == null && al == null && aa == null) return null;
        return new Fields(t, a, al, aa);
    }

    private static JsonNode findTrack(JsonNode release, String trackMbid, String recordingMbid) {
        JsonNode byRecording = null;
        for (JsonNode medium : release.path("media")) {
            for (JsonNode t : medium.path("tracks")) {
                if (trackMbid != null && !trackMbid.isBlank() && trackMbid.equals(t.path("id").asText(""))) return t;
                if (byRecording == null && recordingMbid != null && !recordingMbid.isBlank()
                        && recordingMbid.equals(t.path("recording").path("id").asText(""))) byRecording = t;
            }
        }
        return byRecording;
    }

    private static void add(List<String> l, String s) {
        if (s != null && !s.isBlank() && !l.contains(s.trim())) l.add(s.trim());
    }

    /** Crédit complet (« Major Lazer feat. MØ & DJ Snake ») puis chaque nom seul. */
    private static void addCredits(List<String> l, JsonNode credit) {
        if (!credit.isArray() || credit.isEmpty()) return;
        StringBuilder full = new StringBuilder();
        for (JsonNode c : credit) full.append(c.path("name").asText("")).append(c.path("joinphrase").asText(""));
        add(l, full.toString());
        for (JsonNode c : credit) {
            add(l, c.path("name").asText(""));
            add(l, c.path("artist").path("name").asText(""));
        }
    }

    // ── Détection : ce texte a-t-il pu sortir de l'ancienne capitalisation ? ──────────────────────────────────────────

    /**
     * Vrai si {@code s} est inchangé par l'ancien algorithme (avant 2026-12-05) : tout texte qu'il a produit l'est.
     * Sert à ne questionner MusicBrainz que pour les fichiers qui ont pu passer par lui.
     */
    public static boolean couldBeLegacyOutput(String s, Set<String> lowercase, Set<String> prefixes) {
        if (s == null || s.isBlank()) return true;
        return s.equals(legacyFix(s, lowercase, prefixes));
    }

    /** L'ancien TitleCaseFixer.fix(), tel qu'il était (sans liste de majuscules, vide chez l'utilisateur). */
    static String legacyFix(String s, Set<String> lowercase, Set<String> prefixes) {
        String[] words = s.trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) out.append(' ');
            out.append(legacyWord(words[i], i == 0 || i == words.length - 1, lowercase, prefixes));
        }
        return out.toString();
    }

    private static String legacyWord(String w, boolean edge, Set<String> lowercase, Set<String> prefixes) {
        if (w.isEmpty()) return w;
        String lower = w.toLowerCase();
        for (String prefix : prefixes) {
            if (prefix.isBlank()) continue;
            String p = prefix.toLowerCase();
            if (lower.startsWith(p) && w.length() > p.length()) return legacyCap(prefix) + legacyCap(w.substring(p.length()));
        }
        if (!edge && lowercase.contains(lower)) return lower;
        String[] parts = w.split("-", -1);
        if (parts.length == 1) return legacyCap(w);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('-');
            sb.append(legacyCap(parts[i]));
        }
        return sb.toString();
    }

    private static String legacyCap(String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase();
    }

}
