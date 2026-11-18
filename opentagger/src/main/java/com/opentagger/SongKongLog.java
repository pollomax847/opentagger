package com.opentagger;

import org.jsoup.parser.Parser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lecture des journaux de SongKong (demande utilisateur 2026-11-18 : « faire en sorte qu'OpenTagger arrive à lire les logs
 * de SongKong »). LECTURE SEULE : rien n'est jamais écrit dans le dossier de SongKong.
 *
 * <p>Ce qui est lu, et pourquoi pas le reste :
 * <ul>
 *   <li>{@code Reports/local_reports.html} — la liste des tâches (une ligne par passage : dossier, début/fin, chargés,
 *       reconnus, enregistrés, effacés). 40 Ko, c'est l'index que SongKong affiche lui-même.</li>
 *   <li>{@code Reports/<Nom>/<Nom>_errors.html} — le « Journal d'activité » de chaque tâche : une entrée par événement,
 *       avec le dossier ou le fichier concerné (album reconnu avec son score, album écarté et pourquoi, fichier dont
 *       l'empreinte est impossible, fichier effacé comme doublon, fichier déplacé…). C'est la seule partie lisible par
 *       un humain : les {@code Logs/songkong_debug*.log} (1,6 Go, 20 Mo par fichier) sont la trace interne de ses
 *       algorithmes ({@code RecordingOnlyMatcher:findMostPopularReleaseId:GRAVE} × 190 000), sans rien d'utile à
 *       montrer.</li>
 * </ul>
 * Jamais de parcours des sous-dossiers des rapports : celui d'une grosse tâche contient 116 000 fichiers
 * (une page HTML par morceau), le simple listing prend des minutes. Le chemin du journal se construit à partir du nom.
 */
public final class SongKongLog {

    private SongKongLog() {}

    /** Nature d'une entrée du journal, déduite du message (les niveaux de SongKong seuls ne disent pas grand-chose). */
    public enum Kind {
        DELETED("Effacé"),
        UNREADABLE("Fichier illisible"),
        ERROR("Erreur de SongKong"),
        REJECTED("Album écarté"),
        MATCHED("Reconnu"),
        MOVED("Rangement"),
        OTHER("Autre");

        /** Libellé français (clé I18n). */
        public final String label;
        Kind(String label) { this.label = label; }
    }

    /** Une tâche SongKong (une ligne de l'index des rapports). Les compteurs sont gardés tels quels ("-" = sans objet). */
    public record Run(String name, String folder, LocalDateTime start, LocalDateTime end, String duration,
                      boolean preview, String loaded, String musicBrainz, String saved, String deleted, Path dir) {
        /** Le « Journal d'activité » de cette tâche. */
        public Path journal() { return dir.resolve(name + "_errors.html"); }
        /** La page d'accueil du rapport complet de SongKong. */
        public Path report()  { return dir.resolve(name + ".html"); }
        /** "FixSongs", "DeleteDuplicates"… */
        public String task()  { return name.replaceFirst("Report\\d*$", ""); }
        /** Libellé français de la tâche (clé I18n). */
        public String taskLabel() { return SongKongLog.taskLabel(task()); }
    }

    /** Une entrée du journal d'activité. {@code path} : dossier ou fichier concerné (null si le message n'en cite aucun) ;
     *  {@code detail} : le message sans ce chemin ; {@code link} : publication MusicBrainz/Discogs citée (sinon null) ;
     *  {@code score} : score de SongKong pour un album reconnu (sinon null) — trier dessus fait remonter les associations
     *  douteuses (« Jewels in the Crown » d'Aretha Franklin reconnu comme « VH1: Divas Live », score 75). */
    public record Entry(LocalDateTime time, String level, Kind kind, String path, String detail, String link, Integer score) {}

    // ── Emplacement ──────────────────────────────────────────────────────────────────────────────

    /** Dossier de données de SongKong : réglage {@code songkong.folder}, sinon {@code ~/.songkong} (Linux, Windows, macOS). */
    public static Path folder() {
        String s = Config.get().str("songkong.folder", "");
        return s.isBlank() ? Paths.get(System.getProperty("user.home"), ".songkong") : Paths.get(s);
    }

    public static Path reportsDir(Path songKongFolder) { return songKongFolder.resolve("Reports"); }

    /** SongKong tourne-t-il en ce moment (interface web ou ligne de commande) ? Sa tâche en cours n'a pas encore de journal. */
    public static boolean isRunning() {
        try {
            return ProcessHandle.allProcesses().anyMatch(p -> p.info().commandLine()
                    .map(c -> RUNNING_JAR.matcher(c).find()).orElse(false));
        } catch (Exception e) {
            return false;
        }
    }
    private static final Pattern RUNNING_JAR = Pattern.compile("songkong-[0-9.]+\\.jar");

    // ── Liste des tâches ─────────────────────────────────────────────────────────────────────────

    /** Toutes les tâches, la plus récente d'abord. Liste vide si SongKong n'a jamais rien rangé ici. */
    public static List<Run> runs(Path songKongFolder) throws IOException {
        Path reports = reportsDir(songKongFolder);
        if (!Files.isDirectory(reports)) return List.of();
        List<Run> out = new ArrayList<>();
        for (String index : new String[]{"local_reports.html", "reports.html"}) {
            Path p = reports.resolve(index);
            if (Files.isRegularFile(p)) { out.addAll(parseIndex(Files.readString(p, StandardCharsets.UTF_8), reports)); break; }
        }
        // Rapports absents de l'index : SongKong ne liste que les tâches depuis la création de SA base (une base remise à neuf
        // efface donc l'index, pas les rapports). Un seul niveau de listing, 160 entrées.
        Set<String> known = new HashSet<>();
        for (Run r : out) known.add(r.name());
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(reports)) {
            for (Path d : ds) {
                String name = d.getFileName().toString();
                if (known.contains(name) || !REPORT_NAME.matcher(name).matches()) continue;
                BasicFileAttributes a;
                try { a = Files.readAttributes(d, BasicFileAttributes.class); } catch (IOException e) { continue; }
                if (!a.isDirectory()) continue;
                LocalDateTime t = LocalDateTime.ofInstant(a.lastModifiedTime().toInstant(), ZoneId.systemDefault());
                out.add(new Run(name, FOLDERS.getOrDefault(d, ""), t, t, "", false, "", "", "", "", d));
            }
        }
        out.sort(Comparator.comparing((Run r) -> r.end() != null ? r.end() : r.start(),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Run::name, Comparator.reverseOrder()));
        return out;
    }
    private static final Pattern REPORT_NAME = Pattern.compile("[A-Za-z]+Report\\d+");

    // « Le dossier sélectionné:<b>/mnt/ssd/Musiques</b> » : dans les 8 premiers Ko de la page d'accueil d'un rapport (qui peut
    // faire 8 Mo) — on n'en lit que 32 Ko.
    private static final Pattern SELECTED_FOLDER = Pattern.compile(
            "(?:dossier sélectionné|[Ss]elected [Ff]older)\\s*:\\s*(?:</?b>\\s*)*([^<]+)");

    private static final Map<Path, String> FOLDERS = new ConcurrentHashMap<>();

    /** Complète le dossier des tâches absentes de l'index, lu en tête de leur rapport. À part de {@link #runs} : 70 lectures
     *  de 32 Ko ont pris 20 s à froid sur ce disque partagé (2026-11-18), la liste s'affiche d'abord sans eux. */
    public static List<Run> withFolders(List<Run> runs) {
        List<Run> out = new ArrayList<>(runs.size());
        for (Run r : runs) {
            if (!r.folder().isEmpty()) { out.add(r); continue; }
            String f = FOLDERS.computeIfAbsent(r.dir(), d -> selectedFolder(d.resolve(r.name() + ".html")));
            out.add(f.isEmpty() ? r : new Run(r.name(), f, r.start(), r.end(), r.duration(), r.preview(), r.loaded(),
                    r.musicBrainz(), r.saved(), r.deleted(), r.dir()));
        }
        return out;
    }

    /** Dossier traité par une tâche absente de l'index, lu en tête de son rapport ; "" si introuvable. */
    static String selectedFolder(Path reportPage) {
        try (java.io.InputStream in = Files.newInputStream(reportPage)) {
            String head = new String(in.readNBytes(32 * 1024), StandardCharsets.UTF_8);
            Matcher m = SELECTED_FOLDER.matcher(head);
            return m.find() ? text(m.group(1)) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static final Pattern ROW  = Pattern.compile("<tr\\b[^>]*>(.*?)</tr>", Pattern.DOTALL);
    private static final Pattern CELL = Pattern.compile("<td\\b[^>]*>(.*?)</td>", Pattern.DOTALL);
    private static final Pattern NAME_LINK = Pattern.compile(">\\s*([A-Za-z]+Report\\d+)\\s*</a>");

    /** Lignes de l'index de SongKong : Nom, Dossier, Début, Fin, Durée, Aperçu, Chargés, MusicBrainz, Discogs, Pochettes,
     *  BPM, Terminés, Enregistrés, Doublons, Effacés (ordre fixe des colonnes, les en-têtes sont traduits). */
    static List<Run> parseIndex(String html, Path reportsDir) {
        List<Run> out = new ArrayList<>();
        Matcher rm = ROW.matcher(html);
        while (rm.find()) {
            List<String> cells = new ArrayList<>();
            Matcher cm = CELL.matcher(rm.group(1));
            while (cm.find()) cells.add(cm.group(1));
            if (cells.size() < 5) continue;
            Matcher nm = NAME_LINK.matcher(cells.get(0));
            if (!nm.find()) continue;
            String name = nm.group(1);
            out.add(new Run(name, text(cells.get(1)), parseTime(text(cells.get(2))), parseTime(text(cells.get(3))),
                    text(cells.get(4)), cells.size() > 5 && text(cells.get(5)).toLowerCase(Locale.ROOT).startsWith("y"),
                    cell(cells, 6), cell(cells, 7), cell(cells, 12), cell(cells, 14), reportsDir.resolve(name)));
        }
        return out;
    }

    private static String cell(List<String> cells, int i) { return i < cells.size() ? text(cells.get(i)) : ""; }

    // ── Journal d'activité ───────────────────────────────────────────────────────────────────────

    private record Cached(long mtime, long size, List<Entry> entries) {}
    private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();

    /** Entrées du journal d'activité d'une tâche (dans l'ordre du fichier). Liste vide si la tâche n'en a pas.
     *  Relu seulement si le fichier a changé (12 Mo pour une grosse tâche). */
    public static List<Entry> journal(Run run) throws IOException {
        Path p = run.journal();
        BasicFileAttributes a;
        try { a = Files.readAttributes(p, BasicFileAttributes.class); }
        catch (java.nio.file.NoSuchFileException e) { return List.of(); }
        long mtime = a.lastModifiedTime().toMillis();
        Cached c = CACHE.get(p);
        if (c != null && c.mtime() == mtime && c.size() == a.size()) return c.entries();
        List<Entry> entries = parseJournal(Files.readString(p, StandardCharsets.UTF_8));
        CACHE.put(p, new Cached(mtime, a.size(), entries));
        return entries;
    }

    private static final Pattern ENTRY = Pattern.compile(
            "<div class=\"alert alert-(\\w+) log-entry\"[^>]*>\\s*<h5[^>]*>(.*?)</h5>\\s*<p>(.*?)</p>\\s*</div>", Pattern.DOTALL);
    private static final Pattern LINK = Pattern.compile("<a\\b[^>]*href=['\"]([^'\"]+)['\"]");

    static List<Entry> parseJournal(String html) {
        List<Entry> out = new ArrayList<>();
        Matcher m = ENTRY.matcher(html);
        while (m.find()) out.add(entry(m.group(1), parseTime(text(m.group(2))), m.group(3)));
        return out;
    }

    // Les morceaux de message en gras (<b>…</b>) délimitent exactement les chemins : on les marque avant d'enlever le HTML,
    // pour ne jamais deviner où un chemin s'arrête (« Pour /mnt/…/Micros : La correspondance… »).
    private static final char B = '\u0001', E = '\u0002';
    private static final String ABS = "(?:/|[A-Za-z]:\\\\)";

    private static final Pattern P_POUR      = Pattern.compile("^Pour " + B + "(.+?)" + E + " : (.*)$", Pattern.DOTALL);
    private static final Pattern P_ASSOCIES  = Pattern.compile("^" + B + "?(\\d+)" + E + "? morceaux dans le dossier " + B + "(.+?)" + E + " ont été associés à (.*)$", Pattern.DOTALL);
    private static final Pattern P_MAJ       = Pattern.compile("^Mise à jour de " + B + "?(\\d+)" + E + "? morceaux dans le dossier " + B + "(.+?)" + E + " (.*)$", Pattern.DOTALL);
    private static final Pattern P_REJETEE   = Pattern.compile("^Correspondance rejetée pour " + B + "?(\\d+)" + E + "? morceaux dans le dossier " + B + "(.+?)" + E + " (.*)$", Pattern.DOTALL);
    private static final Pattern P_MORCEAUX  = Pattern.compile("^" + B + "?(\\d+)" + E + "? morceaux dans le dossier " + B + "(.+?)" + E + " (.*)$", Pattern.DOTALL);
    private static final Pattern P_DOSSIER   = Pattern.compile("^(?:Dossier|Folder) " + B + "(.+?)" + E + " (.*)$", Pattern.DOTALL);
    private static final Pattern P_ACOUSTID  = Pattern.compile("^(?:Warning:)?Impossible de récupérer un ID acoustique pour la morceau [\\d,.\\s\u00a0\u202f]* ?fichier (.+?) car (.*)$", Pattern.DOTALL);
    private static final Pattern P_DELETE    = Pattern.compile("^Delete:(.+)$", Pattern.DOTALL);
    private static final Pattern P_EMPTY_DIR = Pattern.compile("^Deleting Empty subfolder:(.+)$", Pattern.DOTALL);
    private static final Pattern P_SUPPR     = Pattern.compile("^Suppression de (.+)$", Pattern.DOTALL);
    private static final Pattern P_DEPLACE   = Pattern.compile("^(Déplacement|Copie) de (.+) vers (" + ABS + ".*)$", Pattern.DOTALL);
    private static final Pattern P_CONFLIT   = Pattern.compile("^(?:Warning:)?Le nouveau nom du fichier est entré en conflit, renommé à nouveau de (.+) à (" + ABS + ".*)$", Pattern.DOTALL);
    private static final Pattern P_SHORT     = Pattern.compile("^Shortened Path from (.+) to (" + ABS + ".*)$", Pattern.DOTALL);
    private static final Pattern P_MASK      = Pattern.compile("^For song (.+) the new mask gives an empty filename so ignoring$", Pattern.DOTALL);
    // Suites de phrases (après le dossier), titre et artiste en gras.
    private static final Pattern R_ASSOC     = Pattern.compile("^.*? intitulé " + B + "(.+?)" + E + " de " + B + "(.+?)" + E + " avec un score de " + B + "?(\\d+)" + E + "?.*$", Pattern.DOTALL);
    private static final Pattern R_DISCOGS   = Pattern.compile("^vers la publication Discogs .*? avec le titre " + B + "(.+?)" + E + " de " + B + "(.+?)" + E + ".*$", Pattern.DOTALL);
    private static final Pattern R_PREVIOUS  = Pattern.compile("^ont été mis à jour vers la version précédemment associée .*? intitulée " + B + "(.+?)" + E + ".*$", Pattern.DOTALL);
    private static final Pattern R_REJ_GROUP = Pattern.compile("^avec .*? intitulé " + B + "(.+?)" + E + " de " + B + "(.+?)" + E + " car (.*)$", Pattern.DOTALL);
    private static final Pattern R_REJ       = Pattern.compile("^La correspondance avec .*? ayant pour titre " + B + "(.+?)" + E + " a été rejetée car (.*)$", Pattern.DOTALL);
    private static final Pattern R_NONE      = Pattern.compile("^La correspondance avec .*? ayant pour titre " + B + "(.+?)" + E + " n'a trouvé aucune correspondance.*$", Pattern.DOTALL);
    private static final Pattern P_BARE_PATH = Pattern.compile("^(" + ABS + "[^\\n]*)$");
    // Sans gras celui-là : « Pour /mnt/…/David Guetta, il y a trop de morceaux (1) sur le disque 1 pour l'édition … »
    private static final Pattern P_POUR_VIRG = Pattern.compile("^Pour (" + ABS + ".+?), (il y a .*)$", Pattern.DOTALL);
    private static final Pattern P_NOT_FOUND = Pattern.compile("^Unable to read file from filesystem:(" + ABS + ".+?) Unable to find:.*$", Pattern.DOTALL);
    // Erreurs anglaises de SongKong de la forme « Texte:/chemin[:raison] » (Unable to match song to MusicBrainz:/…:could not
    // execute statement). Un chemin contenant « : » serait coupé là — rare sous Linux ; le reste passe alors dans la raison.
    private static final Pattern P_EN_PATH   = Pattern.compile("^([A-Za-z][^:/]{2,80}):(" + ABS + "[^:]+?)(?::\\s*(.*))?$", Pattern.DOTALL);
    private static final String NOT_FOUND = "Fichier introuvable (déplacé ou effacé pendant le travail de SongKong ?)";
    private static final Map<String, String> EN_LABELS = Map.of(
            "Unable to match song to MusicBrainz",  "Recherche MusicBrainz impossible pour ce morceau",
            "Unable to match group to MusicBrainz", "Recherche MusicBrainz impossible pour ce dossier",
            "Unable to find audio file for",        NOT_FOUND,
            "Unable to find",                       NOT_FOUND,
            "Unable to Update Group from Discogs",  "Mise à jour Discogs impossible");

    private static Entry entry(String level, LocalDateTime time, String msgHtml) {
        String link = null;
        if (msgHtml.contains("href")) {
            Matcher lm = LINK.matcher(msgHtml);
            if (lm.find()) link = Parser.unescapeEntities(lm.group(1), true);
        }
        String marked = text(B_CLOSE.matcher(B_OPEN.matcher(msgHtml).replaceAll(String.valueOf(B))).replaceAll(String.valueOf(E)));
        Kind byLevel = "danger".equals(level) ? Kind.ERROR : Kind.OTHER;
        Matcher m;
        String path = null, detail;
        Integer score = null;
        Kind kind;
        // Détails réécrits sans l'identifiant de la publication (le bouton « Voir la publication » l'ouvre) : le titre et le score
        // d'abord, c'est ce qu'on cherche des yeux. Sinon, la phrase de SongKong telle quelle.
        Matcher r;
        if ((m = P_ASSOCIES.matcher(marked)).matches()) {
            path = m.group(2); kind = Kind.MATCHED;
            if ((r = R_ASSOC.matcher(m.group(3))).matches()) score = Integer.valueOf(r.group(3));
            detail = r.matches()
                    ? I18n.t("%s morceau(x) → « %s » de %s", m.group(1), r.group(1), r.group(2))
                    : m.group(1) + " morceau(x) associé(s) à " + m.group(3);
        } else if ((m = P_MAJ.matcher(marked)).matches()) {
            path = m.group(2); kind = Kind.MATCHED;
            detail = (r = R_DISCOGS.matcher(m.group(3))).matches()
                    ? I18n.t("%s morceau(x) → « %s » de %s (Discogs)", m.group(1), r.group(1), r.group(2))
                    : "Mise à jour de " + m.group(1) + " morceau(x) " + m.group(3);
        } else if ((m = P_REJETEE.matcher(marked)).matches()) {
            path = m.group(2); kind = Kind.REJECTED;
            detail = (r = R_REJ_GROUP.matcher(m.group(3))).matches()
                    ? I18n.t("« %s » de %s écarté pour %s morceau(x) : %s", r.group(1), r.group(2), m.group(1), r.group(3))
                    : "Correspondance rejetée pour " + m.group(1) + " morceau(x) " + m.group(3);
        } else if ((m = P_MORCEAUX.matcher(marked)).matches()) {
            path = m.group(2); kind = "success".equals(level) ? Kind.MATCHED : byLevel;
            detail = (r = R_PREVIOUS.matcher(m.group(3))).matches()
                    ? I18n.t("%s morceau(x) → « %s » (album déjà associé avant)", m.group(1), r.group(1))
                    : m.group(1) + " morceau(x) " + m.group(3);
        } else if ((m = P_POUR.matcher(marked)).matches()) {
            path = m.group(1);
            if ((r = R_REJ.matcher(m.group(2))).matches()) {
                kind = Kind.REJECTED; detail = I18n.t("« %s » écarté : %s", r.group(1), r.group(2));
            } else if ((r = R_NONE.matcher(m.group(2))).matches()) {
                kind = Kind.REJECTED; detail = I18n.t("« %s » écarté : aucune piste ne correspond", r.group(1));
            } else {
                detail = capitalize(m.group(2));
                kind = detail.contains("rejetée") || detail.contains("aucune correspondance") ? Kind.REJECTED : byLevel;
            }
        } else if ((m = P_DOSSIER.matcher(marked)).matches()) {
            path = m.group(1); kind = byLevel; detail = capitalize(m.group(2));
        } else {
            String plain = clean(marked);
            if ((m = P_ACOUSTID.matcher(plain)).matches()) {
                path = m.group(1); kind = Kind.UNREADABLE; detail = I18n.t("Empreinte audio impossible : %s", m.group(2));
            } else if ((m = P_DELETE.matcher(plain)).matches()) {
                path = m.group(1); kind = Kind.DELETED; detail = I18n.t("Effacé par SongKong (doublon)");
            } else if ((m = P_EMPTY_DIR.matcher(plain)).matches()) {
                path = m.group(1); kind = Kind.MOVED; detail = I18n.t("Dossier vide supprimé");
            } else if ((m = P_SUPPR.matcher(plain)).matches()) {
                path = m.group(1); kind = Kind.MOVED; detail = I18n.t("Supprimé après rangement");
            } else if ((m = P_DEPLACE.matcher(plain)).matches()) {
                path = m.group(2); kind = Kind.MOVED;
                detail = I18n.t("Copie".equals(m.group(1)) ? "Copié vers %s" : "Déplacé vers %s", m.group(3));
            } else if ((m = P_CONFLIT.matcher(plain)).matches()) {
                path = m.group(1); kind = Kind.MOVED; detail = I18n.t("Nom déjà pris, rangé sous %s", m.group(2));
            } else if ((m = P_SHORT.matcher(plain)).matches()) {
                path = m.group(2); kind = Kind.MOVED; detail = I18n.t("Chemin trop long, raccourci");
            } else if ((m = P_MASK.matcher(plain)).matches()) {
                path = m.group(1); kind = byLevel; detail = I18n.t("Pas renommé : le masque de nom donne un nom vide (tags manquants)");
            } else if ((m = P_BARE_PATH.matcher(plain)).matches()) {
                path = m.group(1); kind = byLevel; detail = I18n.t("SongKong signale un problème sans en donner la raison");
            } else if ((m = P_POUR_VIRG.matcher(plain)).matches()) {
                path = m.group(1); kind = byLevel; detail = capitalize(m.group(2));
            } else if ((m = P_NOT_FOUND.matcher(plain)).matches()) {
                path = m.group(1); kind = byLevel; detail = I18n.t(NOT_FOUND);
            } else if ((m = P_EN_PATH.matcher(plain)).matches()) {
                path = m.group(2); kind = byLevel;
                String label = EN_LABELS.containsKey(m.group(1)) ? I18n.t(EN_LABELS.get(m.group(1))) : m.group(1);
                detail = m.group(3) == null || m.group(3).isBlank() ? label : label + " : " + m.group(3);
            } else {
                kind = byLevel; detail = plain;
            }
        }
        return new Entry(time, level, kind, path == null ? null : clean(path).trim(), clean(detail).trim(), link, score);
    }

    // ── Outils ───────────────────────────────────────────────────────────────────────────────────

    private static final DateTimeFormatter SK_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("yyyy MMM d HH:mm:ss").toFormatter(Locale.ENGLISH);

    /** "2026 Nov 10 00:27:26" (format des rapports SongKong, mois anglais quelle que soit la langue) ; null si illisible. */
    static LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDateTime.parse(s.trim().replaceAll("\\s+", " "), SK_TIME); }
        catch (DateTimeParseException e) { return null; }
    }

    /** HTML → texte : balises retirées, entités décodées, blancs normalisés. */
    static String text(String html) {
        String s = html.indexOf('<') >= 0 ? TAG.matcher(html).replaceAll("") : html;
        if (s.indexOf('&') >= 0) s = Parser.unescapeEntities(s, false);
        return WS.matcher(s.replace('\u00a0', ' ')).replaceAll(" ").strip();   // strip(), pas trim() : trim() mange les marqueurs B/E du gras
    }
    // Pr\u00e9compil\u00e9s : String.replaceAll recompile son motif \u00e0 chaque appel (\u00d7200 000 entr\u00e9es, 7,8 s pour un journal de 19 Mo).
    private static final Pattern TAG     = Pattern.compile("<[^>]+>");
    private static final Pattern WS      = Pattern.compile("[ \\t\\r\\n]+");
    private static final Pattern B_OPEN  = Pattern.compile("<b\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern B_CLOSE = Pattern.compile("</b>", Pattern.CASE_INSENSITIVE);

    private static String clean(String s) { return s.replace(String.valueOf(B), "").replace(String.valueOf(E), ""); }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Libellé français d'un type de tâche SongKong (clé I18n) ; le nom brut pour un type inconnu. */
    public static String taskLabel(String task) {
        return switch (task) {
            case "FixSongs"           -> "Corriger les chansons";
            case "DeleteDuplicates"   -> "Supprimer les doublons";
            case "RenameFiles"        -> "Renommer et ranger";
            case "AutoEdit"           -> "Correction automatique";
            case "Bandcamp"           -> "Bandcamp";
            case "Status"             -> "État de la bibliothèque";
            case "UndoChanges"        -> "Annuler des modifications";
            case "WatchSongs"         -> "Surveiller un dossier";
            case "FixCharsetEncoding" -> "Corriger l'encodage";
            case "AddToMusicBrainz"   -> "Ajouter à MusicBrainz";
            case "MetaGrater"         -> "MetaGrater";
            case "NaimImportMetadata" -> "Import Naim";
            default                   -> task;
        };
    }
}
