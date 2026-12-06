package com.opentagger;

import com.opentagger.model.TagInfo;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;

/**
 * Corrections locales identiques aux 28 tâches de l'autocorrecteur Jaikoz :
 *  - Capitalisation (title case)
 *  - Extraction artiste "feat." depuis le titre
 *  - Extraction des métadonnées depuis le nom de fichier (si tags vides)
 *  - Normalisation du genre contre genrelist.txt
 *  - Détection musique classique (compositeurs/chefs embarqués)
 */
public class LocalCorrector {

    // Articles/prépositions non capitalisés (sauf en début de titre) — règle title case anglais
    private static final Set<String> LOWER_WORDS = Set.of(
            "a", "an", "the", "and", "but", "or", "nor", "for", "so", "yet",
            "at", "by", "in", "of", "on", "to", "up", "as", "it", "is"
    );

    // Patterns feat. — même logique que scripter.properties de Jaikoz
    private static final List<Pattern> FEAT_PATTERNS = List.of(
            Pattern.compile("\\s*[\\(\\[]\\s*(?:feat\\.?|ft\\.?|featuring)\\s+([^\\)\\]]+)[\\)\\]]", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\s+(?:feat\\.?|ft\\.?|featuring)\\s+(.+)$", Pattern.CASE_INSENSITIVE)
    );

    // Patterns d'extraction depuis le nom de fichier
    // Le préfixe disque-piste optionnel ("1-01 - ...") est absorbé AVANT le numéro de piste
    // capturé : sans ça, "1-01 - Wale - Bad.mp3" donnait piste="1", artiste="01", titre="Wale - Bad".
    // Disque sur UN chiffre, et un tiret collé au numéro ne peut pas être suivi d'un chiffre : « 54-40 - Ocean Pearl » est le
    // groupe 54-40 (ni le disque 54 piste 40, ni la piste 54 de l'artiste « 40 ») ; « 01 - 113 - Au summum » reste 113.
    private static final Pattern FILE_TRACK_ARTIST_TITLE = Pattern.compile(
            "^(?:\\d-)?(\\d{1,3})(?:\\s*\\.\\s*|\\s+[-–]\\s*|[-–]\\s+|[-–](?=\\D))(.+?)\\s*[-–]\\s*(.+)$");
    // Le tiret ENTOURÉ d'espaces d'abord (« 54-40 - Ocean Pearl »), sinon le premier tiret venu.
    private static final Pattern FILE_ARTIST_TITLE_SPACED = Pattern.compile("^(.+?)\\s+[-–]\\s+(.+)$");
    private static final Pattern FILE_ARTIST_TITLE       = Pattern.compile("^(.+?)\\s*[-–]\\s*(.+)$");

    private Set<String>  genreList       = new LinkedHashSet<>();
    private Set<String>  classicalNames  = new HashSet<>();
    private boolean      dataLoaded      = false;

    public LocalCorrector() {
        loadData();
    }

    // ── API publique ────────────────────────────────────────────────────────

    /**
     * Applique toutes les corrections locales dans l'ordre Jaikoz :
     * filename → feat. → capitalisation (seulement sur données filename) → genre → classique
     */
    public void correct(TagInfo info, Path fichier) {
        boolean wasEmpty = info.title.isBlank() && info.artist.isBlank();
        extractFromFilenameIfEmpty(info, fichier);
        removeNumberBeforeArtist(info);
        // Capitaliser UNIQUEMENT les données extraites du nom de fichier (pas les données MB)
        if (wasEmpty) correctCapitalization(info);
        correctFeaturedArtist(info);
        removeDiscnoPadding(info);      // Script 2
        normalizeGenre(info);
        detectClassical(info);          // Script 3 : genre Classical si isClassical
        if (Config.get().correctPunctuation()) correctPunctuation(info);
    }

    // ── 1. Extraction depuis le nom de fichier ──────────────────────────────

    public void extractFromFilenameIfEmpty(TagInfo info, Path fichier) {
        if (!info.title.isBlank() && !info.artist.isBlank()) return;

        String nom = fichier.getFileName().toString();
        // Supprimer l'extension
        int dot = nom.lastIndexOf('.');
        if (dot > 0) nom = nom.substring(0, dot);

        // « 0047. Scream & Shout 2 » : numéro de liste (point + espace), jamais le début d'un nom.
        nom = LIST_NUMBER.matcher(nom).replaceFirst("");

        // Essai "01 - Artiste - Titre"
        Matcher m = FILE_TRACK_ARTIST_TITLE.matcher(nom);
        if (m.matches()) {
            if (info.track.isBlank())  info.track  = m.group(1).trim();
            if (info.artist.isBlank()) info.artist  = titleCase(m.group(2).trim());
            if (info.title.isBlank())  info.title   = titleCase(m.group(3).trim());
            return;
        }

        // Essai "Artiste - Titre" — sauf « 09 - working » : « 09 » est le numéro de piste, pas l'artiste (vu le 2026-12-06 :
        // 12 morceaux de compilations crédités « 09 », « 16 », « 04 »… à la place de Tate McRae & Khalid, Grandaddy…).
        m = FILE_ARTIST_TITLE_SPACED.matcher(nom);
        if (!m.matches()) m = FILE_ARTIST_TITLE.matcher(nom);
        if (m.matches()) {
            String first = m.group(1).trim();
            if (isTrackNumber(first)) {
                if (info.track.isBlank()) info.track = first.replaceFirst("^\\d-", "");
            } else if (info.artist.isBlank()) {
                info.artist = titleCase(first);
            }
            if (info.title.isBlank())  info.title  = titleCase(m.group(2).trim());
        }
    }

    // ── 1b. Pas de numéro devant un artiste ─────────────────────────────────

    /** « 0047. », « 12. » : numéro de liste suivi d'un point et d'une espace. */
    private static final Pattern LIST_NUMBER = Pattern.compile("^\\d{1,4}\\.\\s+(?=\\S)");
    /** « 09 », « 7 », « 1-01 », « 003 » : un numéro de piste (1 ou 2 chiffres, ou commençant par 0), pas « 113 », « 702 »
     *  ni « 54-40 » (un groupe canadien : le numéro de disque n'a qu'un chiffre). */
    private static final Pattern TRACK_NUMBER = Pattern.compile("^(?:\\d-)?(?:\\d{1,2}|0\\d{1,3})$");

    static boolean isTrackNumber(String s) {
        return s != null && TRACK_NUMBER.matcher(s.trim()).matches();
    }

    /**
     * Un artiste qui ne vient pas de MusicBrainz (pas d'identifiant d'artiste : tags d'origine, nom de fichier) ne garde pas
     * de numéro devant son nom — demande de l'utilisateur, 2026-12-06 :
     * <ul>
     *   <li>« 2579. Atlas Touch » → « Atlas Touch » (numéro de liste d'un téléchargeur) ;</li>
     *   <li>« 09 » seul (un numéro de piste) → rien ;</li>
     *   <li>« 1964 - Olympia 64 », identique au nom de l'album, avec « Johnny Hallyday » en artiste de l'album → ce dernier.</li>
     * </ul>
     * Les vrais noms à chiffres (« 113 », « 2Pac », « 50 Cent », « 13 Organisé », « 54-40 ») ne bougent pas, et un artiste
     * trouvé sur MusicBrainz ne perd que le numéro de liste.
     */
    public static void removeNumberBeforeArtist(TagInfo info) {
        // Le numéro de liste part toujours : aucun nom MusicBrainz ne commence par « 2573. », et d'anciennes versions
        // rattachaient à « 2573. Eddy Gross » un identifiant trouvé par recherche floue.
        info.artist = LIST_NUMBER.matcher(info.artist).replaceFirst("").trim();
        info.albumArtist = LIST_NUMBER.matcher(info.albumArtist).replaceFirst("").trim();
        if (info.artistMbid != null && !info.artistMbid.isBlank()) return;
        boolean albumArtistUsable = !info.albumArtist.isBlank() && !isTrackNumber(info.albumArtist)
                && !info.albumArtist.equalsIgnoreCase(info.artist);
        if (isTrackNumber(info.artist)) {
            // Pas l'artiste de l'album à la place : sur « 09 - working » il valait « The Primitives » (faux, c'est Tate McRae
            // & Khalid). Sans artiste, l'empreinte le trouvera.
            info.artist = "";
        } else if (albumArtistUsable && !info.album.isBlank() && info.artist.equalsIgnoreCase(info.album)
                && Character.isDigit(info.artist.charAt(0))) {
            info.artist = info.albumArtist;
        }
    }

    // ── 2. Gestion du "feat." (scripts4 de scripter.properties) ────────────────
    // "Track Artist set to Album Artist and move any additional artists into title"

    // Reste après le préfixe albumArtist qui indique vraiment un "feat." (le cas visé ci-dessous,
    // "Khaled feat. Soprano") — PAS une collaboration à deux artistes crédités (" & ", " x ",
    // " and "…), qui perdrait silencieusement le second artiste sans le récupérer nulle part (le
    // nettoyage du titre juste en dessous ne reconnaît que feat./ft./featuring, pas "&"). Trouvé en
    // direct (2026-08-13) sur "Riton & RAYE" (albumArtist "Riton") collapsé en "Riton" seul —
    // startsWith() suffisait à déclencher le collapse pour N'IMPORTE QUEL second artiste, pas
    // seulement un featuring.
    private static final Pattern FEAT_REMAINDER = Pattern.compile(
            "^\\s*[\\(\\[]?\\s*(feat\\.?|ft\\.?|featuring)\\b.*", Pattern.CASE_INSENSITIVE);

    public void correctFeaturedArtist(TagInfo info) {
        // Script 4 de Jaikoz : remplace l'artiste piste par l'artiste album UNIQUEMENT
        // si l'artiste piste COMMENCE PAR l'artiste album ET que le reste est un vrai "feat."
        // (cas "Khaled feat. Soprano") — voir FEAT_REMAINDER ci-dessus pour pourquoi ce n'est plus
        // un simple startsWith().
        if (!info.albumArtist.isBlank()
                && !info.albumArtist.equalsIgnoreCase("Various Artists")
                && !info.artist.equalsIgnoreCase(info.albumArtist)
                && info.artist.toLowerCase().startsWith(info.albumArtist.toLowerCase())
                && FEAT_REMAINDER.matcher(info.artist.substring(info.albumArtist.length())).matches()) {
            info.artist = info.albumArtist;
        }

        // Nettoyage du feat. résiduel dans le titre (toujours utile)
        if (info.title.isBlank()) return;
        for (Pattern p : FEAT_PATTERNS) {
            Matcher m = p.matcher(info.title);
            if (m.find()) {
                info.title = info.title.substring(0, m.start()).trim();
                break;
            }
        }
    }

    // ── 2b. Script 2 : Remove disc number padding ─────────────────────────────

    public void removeDiscnoPadding(TagInfo info) {
        if (!info.discNo.isBlank()) {
            info.discNo = info.discNo.replaceFirst("^0+(?!$)", "");
        }
    }

    // ── 3. Capitalisation (toTitleCase de Jaikoz) ───────────────────────────

    public void correctCapitalization(TagInfo info) {
        if (!info.title.isBlank())  info.title  = titleCase(info.title);
        if (!info.artist.isBlank()) info.artist = titleCase(info.artist);
        if (!info.album.isBlank())  info.album  = titleCase(info.album);
    }

    public String titleCase(String s) {
        if (s == null || s.isBlank()) return s;
        String[] words = s.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            // Premier mot toujours en majuscule, articles/prép en minuscule sinon
            if (i == 0 || !LOWER_WORDS.contains(w.toLowerCase())) {
                // Le reste du mot n'était jusqu'ici jamais remis en minuscule — un nom de fichier
                // ripé tout en MAJUSCULES ("METALLICA - ENTER SANDMAN") ressortait tel quel
                // (seule la 1re lettre changeait), alors que la branche LOWER_WORDS juste en
                // dessous fait bien .toLowerCase() sur tout le mot : incohérence entre les deux
                // branches, pas un choix voulu.
                sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase());
            } else {
                sb.append(w.toLowerCase());
            }
        }
        return sb.toString();
    }

    // ── 4. Normalisation du genre (genrelist.txt de Jaikoz) ─────────────────

    public void normalizeGenre(TagInfo info) {
        if (info.genre.isBlank() || genreList.isEmpty()) return;

        // Découper les genres multiples
        String[] parts = info.genre.split(",");
        List<String> normalized = new ArrayList<>();
        for (String part : parts) {
            String g = part.trim();
            String match = findGenre(g);
            normalized.add(match != null ? match : titleCase(g));
        }
        info.genre = String.join(", ", normalized);
    }

    private String findGenre(String input) {
        // Correspondance exacte (insensible à la casse)
        for (String g : genreList) {
            if (g.equalsIgnoreCase(input)) return g;
        }
        String lower = input.toLowerCase();

        // Correspondance par MOT ENTIER (ex. "Rock" dans "Classic Rock") plutôt que sous-chaîne
        // brute : avant ce correctif, le premier match par ORDRE DU FICHIER l'emportait, donc
        // "Rock" (absent tel quel de genrelist.txt) se normalisait silencieusement en "Acid Rock"
        // (première entrée contenant la sous-chaîne "rock", sans rapport avec la proximité réelle
        // du genre) — "Rockabilly" aurait même pu gagner avant "Classic Rock" pour la même raison.
        // Parmi les entrées où `input` apparaît comme mot entier, on garde la plus courte (la plus
        // proche d'une correspondance exacte) ; à égalité, l'ordre du fichier tranche (déterministe).
        String bestWordMatch = null;
        for (String g : genreList) {
            for (String token : g.toLowerCase().split("[^\\p{L}\\p{N}]+")) {
                if (token.equals(lower) && (bestWordMatch == null || g.length() < bestWordMatch.length())) {
                    bestWordMatch = g;
                }
            }
        }
        if (bestWordMatch != null) return bestWordMatch;

        // Repli final : sous-chaîne brute, mais la plus COURTE (la plus proche de l'input) au lieu
        // de la première rencontrée dans le fichier.
        String bestSubstring = null;
        for (String g : genreList) {
            if (g.toLowerCase().contains(lower) || lower.contains(g.toLowerCase())) {
                if (bestSubstring == null || g.length() < bestSubstring.length()) bestSubstring = g;
            }
        }
        return bestSubstring;
    }

    // ── 5. Détection musique classique ──────────────────────────────────────

    public void detectClassical(TagInfo info) {
        if (!classicalNames.isEmpty()) {
            String artist = info.artist.toLowerCase();
            // Bornes de mot (\b), pas un simple contains() — trouvé en direct (audit 2026-09-13,
            // agent dédié) : classical_composers/conductors/people.txt (SongKong/Jaikoz, ~14000
            // noms cumulés) contiennent des entrées courtes ("Ravi", "Jami", "Ovid"...), et
            // artist.contains("ravi") matche n'importe quel artiste dont le nom CONTIENT ces lettres
            // ailleurs qu'un vrai mot — "Travis Scott" (2 Chainz feat. Travis Scott, Rosalía &
            // Travis Scott, Mgk/Yungblud & Travis Barker...) était marqué isClassical=1 à cause de
            // "ravi" niché dans "tRAVIs", vérifié sur de vrais fichiers déjà corrompus dans
            // cache.db. Écrit directement sur le disque (IS_CLASSICAL) sans aucun garde de score,
            // contrairement aux autres correctifs de faux positifs du jour.
            boolean found = classicalNames.stream().anyMatch(name -> {
                String n = name.toLowerCase().trim();
                if (n.isBlank()) return false;
                // Mononyme (aucun espace, ex. "Jesus", "Farinelli", "Gilles" — 159 entrées rien
                // que dans classical_people.txt) : un \bmot\b classique matcherait n'importe quel
                // artiste CONTENANT ce mot courant ailleurs dans son nom, même complet. Trouvé en
                // direct (2026-09-19) sur "Jesus Loves You" (projet dance-pop de Boy George, album
                // "The Martyr Mantras") marqué isClassical=1/genre=Classical à cause du mononyme MB
                // "Jesus" (bde40933-e89b-4f10-8e52-faa040c4cae4, classical_people.txt) — même classe
                // de bug que le correctif \b...\b du 2026-09-13 (Travis Scott / "ravi" dans
                // "tRAVIs"), non couverte par lui : ici la limite de mot matche bel et bien, "Jesus"
                // est un mot entier de l'artiste. Un mononyme classique est crédité SEUL, jamais noyé
                // dans un nom de groupe/artiste plus long : exiger l'égalité exacte du champ artiste
                // entier plutôt qu'un \bmot\b isolé. Les entrées à plusieurs mots (ex. "Jesús López
                // Cobos") gardent le \b...\b existant, une collision complète étant bien moins
                // probable.
                if (!n.contains(" ")) return artist.equals(n);
                return java.util.regex.Pattern
                        .compile("\\b" + java.util.regex.Pattern.quote(n) + "\\b")
                        .matcher(artist).find();
            });
            // Exception ciblée par MBID (voir ClassicalExceptions) : une release peut avoir un
            // artiste au nom coïncidant avec un chef/compositeur classique sans être elle-même
            // classique — repli par identifiant précis là où le garde à bornes de mot ne peut pas
            // trancher.
            if (found && !ClassicalExceptions.isException(info.releaseMbid, info.releaseGroupMbid)) {
                info.isClassical = "1";
            }
        }
        // Script 3 : Set Classical Genre
        if ("1".equals(info.isClassical) && info.genre.isBlank()) {
            info.genre = "Classical";
        }
    }

    // ── 6. Correction de la ponctuation typographique ───────────────────────

    public void correctPunctuation(TagInfo info) {
        info.title       = normPunct(info.title);
        info.artist      = normPunct(info.artist);
        info.album       = normPunct(info.album);
        info.albumArtist = normPunct(info.albumArtist);
    }

    private String normPunct(String s) {
        if (s == null || s.isBlank()) return s;
        return s
            .replace('‘', '\'')   // ' → '
            .replace('’', '\'')   // ' → '
            .replace('‚', '\'')   // ‚ → '
            .replace('ʼ', '\'')   // ʼ → '
            .replace('`', '\'')   // ` → '
            .replace('´', '\'')   // ´ → '
            .replace('“', '"')    // " → "
            .replace('”', '"')    // " → "
            .replace('„', '"')    // „ → "
            .replace('–', '-')    // – → -
            .replace('—', '-')    // — → -
            .replace("…", "...") // … → ...
            .replaceAll("\\s{2,}", " ")
            .trim();
    }

    // ── Chargement des données ───────────────────────────────────────────────

    private void loadData() {
        if (dataLoaded) return;
        loadGenreList();
        loadClassicalNames();
        dataLoaded = true;
    }

    private void loadGenreList() {
        try (InputStream in = getClass().getResourceAsStream("/genrelist.txt");
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String genre = line.replace(";", "").trim();
                if (!genre.isEmpty()) genreList.add(genre);
            }
        } catch (Exception e) { /* ignore */ }
    }

    private void loadClassicalNames() {
        // Les 3 fichiers (composers/conductors/people, format "MBID = Nom", hérités de SongKong/
        // Jaikoz) sont déjà embarqués dans les ressources du jar depuis juin, mais seul
        // conductors.txt (728 noms) était réellement chargé — composers.txt (7752 noms !) et
        // people.txt (6105 noms) restaient inutilisés. Raison d'origine ("ne pas alourdir la
        // mémoire, composers.txt fait 450 Ko") ne tient pas : ~850 Ko de texte brut cumulés →
        // quelques Mo une fois en Set<String>, négligeable pour cette appli. Repéré en direct
        // (2026-08-14) après que l'utilisateur a pointé ces fichiers dans l'install SongKong
        // d'origine — détection classique bien plus large maintenant (composers.txt en particulier
        // couvre nettement plus de noms que les seuls chefs d'orchestre).
        for (String resource : List.of("/classical_composers.txt", "/classical_conductors.txt", "/classical_people.txt")) {
            try (InputStream in = getClass().getResourceAsStream(resource);
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        String name = line.substring(eq + 1).trim();
                        if (!name.isEmpty()) classicalNames.add(name);
                    }
                }
            } catch (Exception e) { /* ignore */ }
        }
    }

}
