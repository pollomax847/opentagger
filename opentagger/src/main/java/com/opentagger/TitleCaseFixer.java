package com.opentagger;

import java.util.Set;

/**
 * Capitalisation automatique optionnelle (Préférences → Tags, capitalize.enabled), inspirée du
 * "AutoEdit"/capitalizer de SongKong. Toujours en aval de toute autre mutation du champ (script
 * utilisateur, enrichissement, translittération) — voir le point d'appel dans TaggingWorker.
 *
 * Comportement volontairement simple (pas de dictionnaire de noms propres) : un mot non couvert par
 * une des trois listes de config est normalisé à "Première lettre majuscule, reste minuscule",
 * ce qui aplatirait une casse interne intentionnelle non listée (ex. "DiCaprio", "LeBron") — c'est
 * le compromis assumé de toute capitalisation automatique par règles plutôt que par dictionnaire ;
 * l'utilisateur ajuste via les listes d'exception s'il rencontre un cas réel dans sa bibliothèque.
 *
 * 2026-12-05 : ne touche plus qu'un champ MAL casé — TOUT EN MAJUSCULES ou tout en minuscules (mêmes seuils que
 * « À corriger », voir LibraryChecks). Jusqu'ici chaque titre de MusicBrainz, déjà correctement casé, était
 * re-cassé mot à mot, et un mot commençant par « ( », « [ » ou un guillemet perdait sa majuscule (seul le
 * premier caractère était mis en majuscule, la parenthèse) : « Seek Bromance (Avicii Vocal Edit) » → « (avicii
 * Vocal Edit) », « Feedback (GHP Orgapella) » → « (ghp Orgapella) », « DJ Snake » → « Dj Snake ».
 */
public class TitleCaseFixer {

    public static String fix(String s, Set<String> lowercase, Set<String> uppercase, Set<String> keepPrefixes) {
        if (s == null || s.isBlank()) return s;
        if (!shouting(s) && !whispering(s)) return s;   // casse mixte = voulue (base de données, nom stylisé)
        String[] words = s.trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) out.append(' ');
            boolean edge = (i == 0 || i == words.length - 1);
            out.append(fixWord(words[i], edge, lowercase, uppercase, keepPrefixes));
        }
        return out.toString();
    }

    private static String fixWord(String word, boolean forceCapitalize,
                                   Set<String> lowercase, Set<String> uppercase, Set<String> keepPrefixes) {
        if (word.isEmpty()) return word;
        String bare = word.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}.]+$", "");
        for (String u : uppercase) {
            if (u.equalsIgnoreCase(bare)) return word.replace(bare, u);
        }
        String lower = word.toLowerCase();
        if (word.startsWith("(") || word.startsWith("[")) forceCapitalize = true;   // début de parenthèse = début de phrase
        for (String prefix : keepPrefixes) {
            if (prefix.isBlank()) continue;
            String p = prefix.toLowerCase();
            if (lower.startsWith(p) && word.length() > p.length()) {
                return capitalizeFirst(prefix) + capitalizeFirst(word.substring(p.length()));
            }
        }
        if (!forceCapitalize && (lowercase.contains(lower) || lowercase.contains(bare.toLowerCase()))) return lower;
        return capitalizeHyphenated(word);
    }

    /** Tout en majuscules, au moins deux mots : « SWEET DREAMS (ARE MADE OF THIS) ». Un seul mot en capitales
     *  (« ABBA », « AC/DC », « INXS ») est le plus souvent un nom voulu ainsi : jamais touché. */
    public static boolean shouting(String s) {
        if (s == null || s.trim().split("\\s+").length < 2) return false;
        int upper = 0;
        for (char ch : s.toCharArray()) {
            if (Character.isLowerCase(ch)) return false;
            if (Character.isUpperCase(ch)) upper++;
        }
        return upper >= 5;
    }

    /** Tout en minuscules : « sweet dreams », « eurythmics ». */
    public static boolean whispering(String s) {
        if (s == null) return false;
        int letters = 0;
        for (char ch : s.toCharArray()) {
            if (Character.isUpperCase(ch)) return false;
            if (Character.isLetter(ch)) letters++;
        }
        return letters >= 4;
    }

    /** Première LETTRE en majuscule, le reste en minuscules ; ce qui précède la première lettre (« ( », « [ »,
     *  guillemet, « ¡ ») est gardé tel quel — sinon c'était la parenthèse qui « prenait » la majuscule. */
    private static String capitalizeFirst(String s) {
        int i = 0;
        while (i < s.length() && !Character.isLetter(s.charAt(i))) i++;
        if (i >= s.length()) return s.toLowerCase();
        return s.substring(0, i) + Character.toUpperCase(s.charAt(i)) + s.substring(i + 1).toLowerCase();
    }

    private static String capitalizeHyphenated(String word) {
        String[] parts = word.split("-", -1);
        if (parts.length == 1) return capitalizeFirst(word);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('-');
            sb.append(capitalizeFirst(parts[i]));
        }
        return sb.toString();
    }
}
