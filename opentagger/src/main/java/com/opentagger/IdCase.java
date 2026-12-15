package com.opentagger;

import com.opentagger.model.TagInfo;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Identifiants écrits dans leur forme officielle : identifiants MusicBrainz et AcoustID en minuscules, ISRC et code pays
 * en majuscules, code de langue en minuscules.
 *
 * <p>Pourquoi (mesuré le 2026-12-15) : ~9 800 fichiers de la bibliothèque portaient des identifiants comme
 * « Ae605918-508e-4efc-9e71-Bd61833be205 », un ISRC « Ussm11306944 », une langue « Eng ». Cause trouvée : le
 * correcteur de majuscules de SongKong (Auto Edit) a dans sa liste de champs tous les identifiants MusicBrainz, l'ISRC,
 * la langue et même l'empreinte AcoustID. Un identifiant est un texte exact : Navidrome, Lidarr et Plex comparent ces
 * valeurs telles quelles, deux pistes d'un même album y deviennent alors deux albums. Une empreinte AcoustID ainsi
 * modifiée est perdue (elle distingue majuscules et minuscules) : on la retire plutôt que de la recopier.
 */
public final class IdCase {

    private IdCase() {}

    /** Champs de TagInfo qui contiennent un (ou plusieurs) identifiant(s) MusicBrainz / AcoustID. */
    public static final String[] UUID_FIELDS = {
            "recordingMbid", "releaseMbid", "releaseGroupMbid", "artistMbid", "albumArtistMbid", "releaseTrackMbid",
            "workMbid", "originalReleaseMbid", "acoustidId"};

    /** Un ou plusieurs UUID (séparés par « ; », « / », « , » ou des espaces), quelle que soit la casse. */
    private static final Pattern UUIDS = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?:\\s*[;/,]\\s*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})*");
    private static final Pattern ISRCS = Pattern.compile("(?i)[a-z]{2}[a-z0-9]{3}\\d{7}(?:\\s*[;/,]\\s*[a-z]{2}[a-z0-9]{3}\\d{7})*");
    private static final Pattern LANG3 = Pattern.compile("[A-Za-z]{3}");
    private static final Pattern COUNTRY2 = Pattern.compile("[A-Za-z]{2}");

    /**
     * Valeurs corrigées, champ par champ (nom du champ TagInfo → nouvelle valeur ; « » = à retirer). Vide si tout est déjà
     * dans la forme officielle. Ne modifie pas {@code t}.
     */
    public static Map<String, String> fixes(TagInfo t) {
        Map<String, String> out = new LinkedHashMap<>();
        if (t == null) return out;
        for (String f : UUID_FIELDS) {
            String v = get(t, f);
            if (v.isEmpty() || !UUIDS.matcher(v.trim()).matches()) continue;
            String low = v.trim().toLowerCase(Locale.ROOT);
            if (!low.equals(v)) out.put(f, low);
        }
        String isrc = nz(t.isrc).trim();
        if (!isrc.isEmpty() && ISRCS.matcher(isrc).matches() && !isrc.equals(isrc.toUpperCase(Locale.ROOT)))
            out.put("isrc", isrc.toUpperCase(Locale.ROOT));
        String lang = nz(t.language).trim();
        if (LANG3.matcher(lang).matches() && !lang.equals(lang.toLowerCase(Locale.ROOT)))
            out.put("language", lang.toLowerCase(Locale.ROOT));
        String country = nz(t.country).trim();
        if (COUNTRY2.matcher(country).matches() && !country.equals(country.toUpperCase(Locale.ROOT)))
            out.put("country", country.toUpperCase(Locale.ROOT));
        if (fingerprintDamaged(t.acoustidFingerprint)) out.put("acoustidFingerprint", "");
        return out;
    }

    /** Remet {@code t} dans la forme officielle. @return le nombre de champs changés */
    public static int normalize(TagInfo t) {
        Map<String, String> f = fixes(t);
        for (Map.Entry<String, String> e : f.entrySet()) set(t, e.getKey(), e.getValue());
        return f.size();
    }

    /**
     * Empreinte AcoustID abîmée par un correcteur de majuscules. Une empreinte compressée de Chromaprint commence toujours
     * par « AQ » (version 1 de l'algorithme, en base64) ; « Aq… » est la trace d'un « Première lettre en majuscule, le
     * reste en minuscules » qui l'a rendue illisible.
     */
    public static boolean fingerprintDamaged(String fp) {
        if (fp == null) return false;
        String s = fp.trim();
        return s.length() > 20 && !s.startsWith("AQ") && s.substring(0, 2).equalsIgnoreCase("AQ");
    }

    private static String get(TagInfo t, String field) {
        try {
            Object v = TagInfo.class.getField(field).get(t);
            return v == null ? "" : v.toString();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("TagInfo." + field, e);   // nom de champ faux : erreur de code, testée
        }
    }

    public static void set(TagInfo t, String field, String value) {
        try {
            TagInfo.class.getField(field).set(t, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("TagInfo." + field, e);
        }
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
