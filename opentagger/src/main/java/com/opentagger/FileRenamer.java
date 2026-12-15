package com.opentagger;

import com.opentagger.model.TagInfo;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Gestion du renommage de fichiers audio avec les 36 masques Jaikoz.
 *
 * Les masques sont stockés au format Jaikoz original dans renamemask.properties :
 *   filenameMasks0=Libellé\:expression_javascript
 *
 * L'expression est évaluée via Nashorn (même moteur que Jaikoz) avec toutes les
 * fonctions utilitaires de Jaikoz (ifnotempty, addClassical, pad, etc.).
 */
public class FileRenamer {

    // Limite le nombre de copies CROSS-DEVICE simultanées (voir moveFile()) — un rename same-device
    // (cas courant, quasi-instantané) n'est jamais concerné. Trouvé en production : la bibliothèque
    // cible et les dossiers scannés sont souvent sur des disques mécaniques DIFFÉRENTS (confirmé sur
    // la machine de l'utilisateur : /home, /mnt/ssd, /mnt/MyBook et /mnt/MyBook/Music sont 4 disques
    // physiques distincts, tous rotationnels) — plusieurs threads d'identification en parallèle
    // (batch.threads) qui finissent tous par écrire sur LE MÊME disque de destination se gênent
    // mutuellement (une tête de disque mécanique ne peut être qu'à un endroit à la fois), au lieu de
    // s'accélérer. Défaut 1 (sérialise complètement les copies cross-device) ; réglable via
    // rename.max_concurrent_cross_device_moves si l'utilisateur a une destination plus rapide (SSD,
    // NAS avec plusieurs disques...).
    private static final java.util.concurrent.Semaphore CROSS_DEVICE_COPY_LIMIT =
            new java.util.concurrent.Semaphore(
                    Math.max(1, Config.get().num("rename.max_concurrent_cross_device_moves", 1)));

    // Sémaphore SÉPARÉ pour TrashHelper (voir moveFile(Path,Path,Semaphore) ci-dessous) — trouvé en
    // direct (2026-09-07) : "supprimer" (corbeille) et le renommage automatique du pipeline de
    // taguage partageaient CROSS_DEVICE_COPY_LIMIT (un seul permis par défaut), donc une suppression
    // demandée par l'utilisateur restait bloquée indéfiniment en Semaphore.acquire() derrière le flux
    // quasi-continu de renommages cross-device de la passe de re-taguage en cours (confirmé par
    // thread-dump : 2 threads de MainFrame.deleteSelectedFiles() parqués sur ce même sémaphore,
    // pendant que 4 autres threads tenaient déjà la queue de renommage) — d'où "la suppression ne
    // fonctionne plus" côté utilisateur alors qu'elle n'était en réalité que privée de tour
    // indéfiniment. Même rationnel de protection anti-thrashing (un disque mécanique ne peut être
    // qu'à un endroit à la fois) donc toujours throttlé — mais dans SA PROPRE file, pour ne plus
    // jamais faire attendre une action interactive derrière un pipeline automatique en arrière-plan.
    // Package-privé (pas private), même raison que moveFile() : TrashHelper le passe explicitement
    // à moveFile(Path,Path,Semaphore) pour ne jamais partager la file d'attente du pipeline auto.
    static final java.util.concurrent.Semaphore TRASH_MOVE_LIMIT =
            new java.util.concurrent.Semaphore(
                    Math.max(1, Config.get().num("rename.max_concurrent_cross_device_moves", 1)));

    // Un verrou par nom de destination CONTESTÉ (pas un verrou global — voir lockFor()) couvrant
    // "vérifier que la cible est libre" + "déplacer" dans rename()/moveToFolder() : sans lui, deux
    // threads du pool batch (batch.threads) visant le même nom de destination (deux fichiers
    // résolvant au même masque) passent TOUS LES DEUX le test Files.exists() avant qu'aucun n'ait
    // bougé son fichier, puis Files.move avec ATOMIC_MOVE (sans REPLACE_EXISTING) écrase quand même
    // silencieusement la destination sur Linux — vérifié empiriquement : rename(2) POSIX remplace
    // toujours la cible, REPLACE_EXISTING ou pas. Le thread qui finit en second gagne, le fichier de
    // l'autre disparaît sans exception. Verrouiller uniquement sur le chemin de base contesté (pas
    // globalement) évite de sérialiser tout le renommage batch pour des fichiers qui ne se disputent
    // jamais le même nom.
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> TARGET_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static Object lockFor(Path baseTarget) {
        return TARGET_LOCKS.computeIfAbsent(baseTarget.toString(), k -> new Object());
    }

    // ── Données des masques ───────────────────────────────────────────────────
    private final List<String> labels      = new ArrayList<>();
    private final List<String> expressions = new ArrayList<>();

    // ── Moteur JavaScript (Nashorn — même lib que Jaikoz) ────────────────────
    private ScriptEngine engine;
    private String       utilFunctions;

    public FileRenamer() {
        loadMasks();
        initEngine();
    }

    // ── Chargement des masques ────────────────────────────────────────────────

    private void loadMasks() {
        Properties props = new Properties();

        // 1. Ressources embarquées dans le JAR
        try (InputStream in = getClass().getResourceAsStream("/renamemask.properties")) {
            if (in != null) props.load(in);
        } catch (IOException e) { /* ignore */ }

        // 2. Surcharge utilisateur ~/.opentagger/renamemask.properties
        Path userFile = Paths.get(Config.configDir() + java.io.File.separator + "renamemask.properties");
        if (Files.exists(userFile)) {
            try (InputStream in = Files.newInputStream(userFile)) { props.load(in); }
            catch (IOException e) { /* ignore */ }
        }

        // 3. Collecter les fonctions utilitaires JS
        StringBuilder sb = new StringBuilder();
        List<String> funcKeys = new ArrayList<>();
        for (String k : props.stringPropertyNames()) {
            if (k.startsWith("javascriptFunctions")) funcKeys.add(k);
        }
        funcKeys.sort(Comparator.comparingInt(k -> {
            try { return Integer.parseInt(k.replace("javascriptFunctions", "")); }
            catch (NumberFormatException e) { return 99; }
        }));
        for (String k : funcKeys) {
            String val = props.getProperty(k, "");
            int colon = val.indexOf(':');
            if (colon >= 0) sb.append(val.substring(colon + 1)).append('\n');
        }
        utilFunctions = sb.toString();

        // 4. Collecter les masques filenameMasks0, filenameMasks1, ...
        List<String> maskKeys = new ArrayList<>();
        for (String k : props.stringPropertyNames()) {
            if (k.startsWith("filenameMasks")) maskKeys.add(k);
        }
        maskKeys.sort(Comparator.comparingInt(k -> {
            try { return Integer.parseInt(k.replace("filenameMasks", "")); }
            catch (NumberFormatException e) { return 99; }
        }));

        for (String k : maskKeys) {
            String val = props.getProperty(k, "");
            int colon  = val.indexOf(':');
            if (colon >= 0) {
                labels.add(val.substring(0, colon).trim());
                expressions.add(val.substring(colon + 1).trim());
            }
        }
    }

    // ── Initialisation Nashorn ────────────────────────────────────────────────

    private void initEngine() {
        try {
            ScriptEngineManager mgr = new ScriptEngineManager();
            engine = mgr.getEngineByName("nashorn");
            if (engine == null) engine = mgr.getEngineByName("js"); // GraalVM fallback
            if (engine != null && !utilFunctions.isBlank()) {
                engine.eval(utilFunctions);
            }
        } catch (Exception e) {
            engine = null; // fallback en mode simple
        }
    }

    // ── API publique ──────────────────────────────────────────────────────────

    public int    maskCount()        { return labels.size(); }
    public String maskLabel(int i)   { return i < labels.size()      ? labels.get(i)      : "Masque " + i; }
    public String maskExpression(int i) { return i < expressions.size() ? expressions.get(i) : ""; }

    /**
     * Déplace le fichier selon le masque, relatif à rootDir.
     * Gère les collisions avec le suffixe (2), (3)…
     */
    /** Lève {@link DuplicateFileException} si {@code existant} est le MÊME AUDIO que {@code fichier}. Le nom et les tags ne comptent
     *  pas (ils peuvent être faux) : copie identique octet pour octet, sinon empreintes Chromaprint comparées. Si l'analyse est
     *  impossible (fpcalc absent, fichier illisible), on ne conclut rien et l'ancien comportement (numérotation) s'applique. */
    private static void rejectIfSameSong(Path existant, Path fichier, TagInfo info) throws DuplicateFileException {
        try {
            if (!Files.isRegularFile(existant) || !Files.isRegularFile(fichier) || Files.isSameFile(existant, fichier)) return;
            if (Files.size(existant) == Files.size(fichier) && Files.mismatch(existant, fichier) == -1L)
                throw new DuplicateFileException(existant, true);
        } catch (DuplicateFileException e) {
            throw e;
        } catch (IOException e) {
            return; // illisible : numérotation comme avant plutôt que de bloquer
        }
        Boolean sameAudio = AudioSimilarity.sameAudio(existant.toFile(), fichier.toFile());
        if (Boolean.TRUE.equals(sameAudio)) throw new DuplicateFileException(existant, false);
    }
    public Path rename(Path fichier, TagInfo info, int maskIndex, Path rootDir) throws IOException {
        if (rootDir == null) rootDir = fichier.getParent();

        String nom = fichier.getFileName().toString();
        String ext = nom.contains(".") ? nom.substring(nom.lastIndexOf('.')) : "";

        String chemin = evaluate(maskIndex, info);
        if (chemin.isBlank()) return null;
        chemin = capPathLength(rootDir.toString(), chemin, ext, IS_WINDOWS);
        chemin = resolveExistingDirs(rootDir, chemin);
        chemin = keepVinylNumber(chemin, nom);
        chemin = stayInCompilationFolder(fichier, rootDir, chemin);
        chemin = uniqueAlbumFolder(fichier, rootDir, chemin, info);

        Path cible = rootDir.resolve(chemin + ext).normalize();
        if (cible.equals(fichier)) return null;

        synchronized (lockFor(cible)) {
            if (cible.getParent() != null) {
                Files.createDirectories(cible.getParent());
                rememberDirs(rootDir, cible.getParent());
            }

            // Résolution de collision
            if (Files.exists(cible)) {
                // Le nom visé est pris par le MÊME morceau (copie identique, ou même enregistrement dans un autre fichier) :
                // inutile de créer « nom (2) », on laisse le fichier où il est et on le signale (Outils → Doublons).
                rejectIfSameSong(cible, fichier, info);
                int n = 2;
                do {
                    cible = rootDir.resolve(chemin + " (" + n++ + ")" + ext).normalize();
                    if (Files.exists(cible) && !cible.equals(fichier)) rejectIfSameSong(cible, fichier, info);
                    // Le candidat de collision retombe sur le fichier LUI-MÊME (cas fréquent : deux
                    // copies identiques déjà présentes, l'une déjà au nom canonique, l'autre déjà
                    // au premier suffixe "(2)" — exactement le nom que cette boucle vient de
                    // proposer) — trouvé en direct 2026-08-01 : sans ce contrôle, la boucle ne
                    // remarque jamais qu'elle vient de reproduire le nom actuel du fichier, continue
                    // au suffixe suivant, et "renomme" (2) en (3) — un déplacement réel sur le
                    // disque qui ne corrige rien, incrémente d'un cran de plus à chaque nouvelle
                    // passe, et gonflait le total annoncé par RenamePreviewDialog sans réorganiser
                    // quoi que ce soit. Déjà à la meilleure place possible compte tenu de la
                    // collision : rien à faire, même verdict que le cas canonique de la ligne 157.
                    if (cible.equals(fichier)) return null;
                    if (cible.getParent() != null) Files.createDirectories(cible.getParent());
                } while (Files.exists(cible) && n < 100);
                if (Files.exists(cible))
                    throw new IOException("Impossible de renommer '"
                            + fichier.getFileName() + "' : 98 fichiers en collision existent déjà.");
            }

            moveFile(fichier, cible);
            rememberAlbum(cible.getParent(), info);
            moveMatchingLrc(fichier, nom, cible);
            moveLocalCoverIfPresent(fichier.getParent(), cible.getParent());
        }
        return cible;
    }

    /**
     * Déplace le fichier ".lrc" associé (même nom de base que l'audio) s'il existe, pour qu'il
     * suive l'audio jusqu'à sa nouvelle destination — sans ça, il reste orphelin dans l'ancien
     * dossier une fois l'audio renommé/déplacé. TagEnrichment.saveEntry() écrit ce fichier AVANT
     * le renommage (lyrics.save_lrc) mais ne le déplace jamais lui-même ; repéré en direct
     * (2026-08-13). Pas de perte silencieuse en cas d'échec ici — deleteEmptyAncestors() (voir son
     * commentaire) refuse déjà de supprimer un dossier contenant encore un ".lrc" non déplacé, donc
     * un échec ne fait "que" laisser le fichier dans l'ancien dossier, jamais le perdre — un échec
     * ne doit donc jamais faire échouer le renommage audio, déjà réussi à ce stade.
     */
    private static void moveMatchingLrc(Path origFichier, String origNom, Path cible) {
        int dot = origNom.lastIndexOf('.');
        if (dot <= 0 || origFichier.getParent() == null || cible.getParent() == null) return;
        Path origLrc = origFichier.getParent().resolve(origNom.substring(0, dot) + ".lrc");
        if (!Files.exists(origLrc)) return;
        String cibleNom = cible.getFileName().toString();
        int cibleDot = cibleNom.lastIndexOf('.');
        String cibleStem = cibleDot > 0 ? cibleNom.substring(0, cibleDot) : cibleNom;
        Path destLrc = cible.getParent().resolve(cibleStem + ".lrc");
        try {
            if (!Files.exists(destLrc)) moveFile(origLrc, destLrc);
        } catch (IOException ignored) {}
    }

    /**
     * Déplace la pochette locale (folder.jpg, cover.jpg…) du dossier d'origine vers le dossier de
     * destination, pour la même raison que {@link #moveMatchingLrc} : sans ça, elle reste dans
     * l'ancien dossier, et {@link #isDeletableLeftover} la traite ensuite comme un simple résidu
     * supprimable (elle l'est presque toujours — CAA/FanArt/Shazam passent AVANT "local" dans
     * {@code cover.provider_order}, donc la pochette locale a déjà été embarquée dans le tag de
     * chaque piste avant ce point la plupart du temps) — mais quand ces fournisseurs échouent tous
     * et que "local" n'a jamais été atteint (ou est désactivé), la pochette locale n'a JAMAIS été
     * embarquée nulle part : la supprimer directement comme résidu la ferait purement et simplement
     * disparaître (pochette perso de l'utilisateur, scan haute résolution, édition différente de
     * celle de MusicBrainz…). Repéré en audit (2026-08-18) sans qu'un cas réel ait encore été
     * signalé — corrigé préventivement plutôt que d'attendre une perte réelle, cohérent avec la
     * préférence utilisateur de rester non-destructif face à un doute. Ne déplace qu'UNE seule fois
     * par dossier (le premier fichier de la piste qui se déplace l'entraîne avec lui) : les pistes
     * suivantes du même dossier trouvent la destination déjà occupée et ne font rien — la copie
     * restée dans l'ancien dossier (si plusieurs pistes y résidaient) retombe alors correctement sur
     * {@link #isDeletableLeftover}, un VRAI doublon puisque la pochette a déjà rejoint sa nouvelle
     * destination.
     */
    private static void moveLocalCoverIfPresent(Path origParent, Path destParent) {
        if (origParent == null || destParent == null || origParent.equals(destParent)) return;
        for (String name : localCoverCandidateNames()) {
            Path src = origParent.resolve(name);
            if (!Files.exists(src)) continue;
            Path dst = destParent.resolve(name);
            try {
                if (!Files.exists(dst)) moveFile(src, dst);
            } catch (IOException ignored) {}
            return; // une seule pochette locale par dossier (même contrat que TagEnrichment.findLocalCover)
        }
    }

    /** Noms de fichiers reconnus comme pochette locale — ensemble fixe (voir
     *  {@link TagEnrichment#LOCAL_COVER_FILENAMES}) plus le nom configuré via {@code cover.filename},
     *  utilisé à la fois pour décider quoi déplacer ({@link #moveLocalCoverIfPresent}) et quoi
     *  considérer comme résidu supprimable après coup ({@link #isDeletableLeftover}) — même liste
     *  dans les deux cas pour ne jamais désynchroniser "ce qu'on déplace" de "ce qu'on peut supprimer". */
    private static List<String> localCoverCandidateNames() {
        List<String> names = new ArrayList<>(TagEnrichment.LOCAL_COVER_FILENAMES);
        String coverBase = Config.get().str("cover.filename", "cover").toLowerCase(Locale.ROOT);
        for (String ext : List.of(".jpg", ".png")) {
            String custom = coverBase + ext;
            if (!names.contains(custom)) names.add(custom);
        }
        return names;
    }

    public Path rename(Path fichier, TagInfo info, int maskIndex) throws IOException {
        return rename(fichier, info, maskIndex, fichier.getParent());
    }

    /** Prévisualise le résultat d'un masque sans déplacer le fichier. */
    public String preview(TagInfo info, int maskIndex, String extension) {
        return evaluate(maskIndex, info) + extension;
    }

    /** Simule la résolution de collision de {@link #rename} SANS toucher au disque — même logique
     *  de suffixe (2), (3)… et même détection "retombe sur le fichier lui-même" (voir son
     *  commentaire), pour que {@code RenamePreviewDialog.compute()} annonce un total fidèle à ce
     *  que rename() fera réellement une fois appliqué (avant ce correctif, l'aperçu comparait
     *  seulement le nom canonique brut et annonçait "sera renommé" pour des doublons qui, en
     *  réalité, ne bougent pas — ou pire, avant le correctif de rename() lui-même, se faisaient
     *  incrémenter en boucle sans jamais se ranger). Pas de verrou (lockFor) ici — une simulation
     *  en lecture seule n'a pas besoin de la garantie anti-course de rename(), et peut légitimement
     *  être périmée d'ici l'Appliquer si d'autres fichiers bougent entre-temps, exactement comme
     *  n'importe quel aperçu. {@code cheminSansExt} : le nom déjà évalué par {@link #preview}
     *  MOINS l'extension — pas ré-évalué ici pour ne pas payer deux fois le coût du moteur
     *  Nashorn (synchronized) sur un aperçu de plusieurs milliers de fichiers.
     *  @return null si rien à faire (déjà au bon nom, ou variante de collision déjà occupée par ce
     *          fichier lui-même) — même contrat que rename(). */
    public static Path previewTarget(Path fichier, Path rootDir, String cheminSansExt, String ext) {
        return previewTarget(fichier, rootDir, cheminSansExt, ext, null);
    }

    /** Idem, avec les tags du fichier : un album homonyme déjà rangé est alors pris en compte (voir {@link #uniqueAlbumFolder}). */
    public static Path previewTarget(Path fichier, Path rootDir, String cheminSansExt, String ext, TagInfo info) {
        cheminSansExt = resolveExistingDirs(rootDir, cheminSansExt);
        cheminSansExt = keepVinylNumber(cheminSansExt, fichier.getFileName().toString());
        cheminSansExt = stayInCompilationFolder(fichier, rootDir, cheminSansExt);
        cheminSansExt = uniqueAlbumFolder(fichier, rootDir, cheminSansExt, info);
        Path cible = rootDir.resolve(cheminSansExt + ext).normalize();
        if (cible.equals(fichier)) return null;
        if (Files.exists(cible)) {
            int n = 2;
            do {
                cible = rootDir.resolve(cheminSansExt + " (" + n++ + ")" + ext).normalize();
                if (cible.equals(fichier)) return null;
            } while (Files.exists(cible) && n < 100);
            if (Files.exists(cible)) return null; // 98 collisions — rename() lèvera la vraie erreur si on applique quand même
        }
        return cible;
    }

    // ── Garde-fous du rangement (2026-10-13) ──────────────────────────────────
    // Aperçu réel de « Renommer les tagués » sur MyBook : des pistes seraient sorties de leur compilation pour rejoindre
    // l'album original de leurs tags (« Compilations/#1's/11 - Mariah Carey - I'll Be There » → « MTV Unplugged »), et les
    // pistes de vinyle « A5 - … » seraient devenues « 00 - … » (numéro perdu, ~2 000 fichiers).

    private static final java.util.regex.Pattern VINYL_NUMBER = java.util.regex.Pattern.compile("^([A-Ha-h]\\d{1,2})\\b");
    private static final java.util.regex.Pattern ZERO_TRACK = java.util.regex.Pattern.compile("^0{1,3}(?=\\s*[-.])");

    /** « 00 - Titre » produit par le masque pour une piste sans numéro, alors que le fichier s'appelait « A5 - … » :
     *  garder « A5 ». */
    static String keepVinylNumber(String chemin, String currentName) {
        if (chemin == null || currentName == null) return chemin;
        java.util.regex.Matcher v = VINYL_NUMBER.matcher(currentName);
        if (!v.find()) return chemin;
        int slash = chemin.lastIndexOf('/');
        String dir = slash >= 0 ? chemin.substring(0, slash + 1) : "";
        String file = chemin.substring(slash + 1);
        java.util.regex.Matcher z = ZERO_TRACK.matcher(file);
        return z.find() ? dir + v.group(1).toUpperCase(Locale.ROOT) + file.substring(z.end()) : chemin;
    }

    /** Un fichier rangé dans un dossier de compilation n'en sort pas : si ses tags l'envoient vers un AUTRE dossier
     *  d'album, seul son nom change, il reste dans son dossier (ses tags sont à revoir, pas l'endroit). */
    static String stayInCompilationFolder(Path fichier, Path rootDir, String chemin) {
        if (fichier == null || rootDir == null || chemin == null) return chemin;
        Path parent = fichier.toAbsolutePath().getParent();
        if (parent == null || !isCompilationFolder(parent)) return chemin;
        Path target = rootDir.resolve(chemin).normalize();
        Path targetDir = target.getParent();
        if (targetDir == null || targetDir.equals(parent)) return chemin;
        if (folderKey(albumDirName(targetDir)).equals(folderKey(albumDirName(parent)))) return chemin;   // même album
        Path kept = parent.resolve(target.getFileName().toString());
        Path root = rootDir.toAbsolutePath().normalize();
        return kept.startsWith(root) ? root.relativize(kept).toString().replace('\\', '/') : kept.toString();
    }

    private static String albumDirName(Path dir) {
        String n = dir.getFileName() == null ? "" : dir.getFileName().toString();
        if (n.trim().matches("(?i)(disc|disque|cd)\\s*\\d+") && dir.getParent() != null && dir.getParent().getFileName() != null)
            return dir.getParent().getFileName().toString();
        return n;
    }

    private static final java.util.regex.Pattern PERFORMER_IN_NAME =
            java.util.regex.Pattern.compile("^\\s*\\d{1,3}\\s*[-.]\\s*(.+?)\\s+-\\s+.+$");

    /** Dossier « …/Compilations/… », ou dont les fichiers « NN - Interprète - Titre » nomment au moins 3 interprètes. */
    static boolean isCompilationFolder(Path dir) {
        for (Path d = dir; d != null && d.getFileName() != null; d = d.getParent())
            if (d.getFileName().toString().equalsIgnoreCase("Compilations")) return true;
        Map<String, String> idx = dirIndex(dir);
        if (idx == null) return false;
        Set<String> performers = new HashSet<>();
        for (String n : idx.values()) {
            java.util.regex.Matcher m = PERFORMER_IN_NAME.matcher(n);
            if (m.matches()) performers.add(folderKey(m.group(1)));
            if (performers.size() >= 3) return true;
        }
        return false;
    }

    // ── Dossiers existants « presque identiques » ────────────────────────────
    // Trouvé 2026-10-12 sur MyBook : 2 271 dossiers d'artistes en plusieurs exemplaires (Jean-Louis Aubert ×4 :
    // « Jean-Louis Aubert », « Jean‐Louis Aubert » avec le trait d'union typographique de MusicBrainz, « Jean‐louis
    // Aubert »…), car le masque recréait un dossier dès que la casse, le trait d'union, l'apostrophe ’, un « _ » à la
    // place d'une espace ou la forme Unicode (é composé/décomposé) différait d'un dossier déjà là. Un nouveau fichier
    // rejoint maintenant le dossier existant au lieu d'en créer une variante.

    /** Clé de comparaison d'un nom de dossier : forme Unicode, casse, tirets, apostrophes, « _ » et espaces ignorés.
     *  Les accents restent significatifs (« Anais » et « Anaïs » ne sont pas fusionnés). */
    static String folderKey(String s) {
        String t = java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFC)
                .replaceAll("[\u2010\u2011\u2012\u2013\u2212]", "-")
                .replaceAll("[\u2018\u2019\u02BC`´]", "'")
                .replace('_', ' ')
                .replaceAll("\\s+", " ").trim()
                .replaceAll("[. ]+$", "");
        return t.toLowerCase(Locale.ROOT);
    }

    /** Entre deux variantes déjà présentes, celle à réutiliser : sans « _ », pas tout en majuscules/minuscules,
     *  trait d'union et apostrophe simples, forme Unicode composée. */
    static String preferredName(String a, String b) {
        return nameScore(b) > nameScore(a) ? b : a;
    }
    private static int nameScore(String n) {
        int sc = 0;
        if (n.indexOf('_') < 0) sc += 8;
        if (!n.equals(n.toUpperCase(Locale.ROOT)) && !n.equals(n.toLowerCase(Locale.ROOT))) sc += 4;
        if (!n.matches(".*[\\u2010\\u2011\\u2019].*")) sc += 2;
        if (java.text.Normalizer.isNormalized(n, java.text.Normalizer.Form.NFC)) sc += 1;
        return sc;
    }

    private static final Map<Path, Map<String, String>> DIR_INDEX = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Path, Long> DIR_INDEX_TS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long DIR_INDEX_TTL_MS = 10 * 60_000L;

    /** Noms présents dans {@code parent}, par clé — une seule lecture du dossier toutes les 10 min (la racine MyBook
     *  compte ~31 000 dossiers d'artistes ; pas un stat() par entrée). */
    private static Map<String, String> dirIndex(Path parent) {
        long now = System.currentTimeMillis();
        Map<String, String> idx = DIR_INDEX.get(parent);
        Long ts = DIR_INDEX_TS.get(parent);
        if (idx != null && ts != null && now - ts < DIR_INDEX_TTL_MS) return idx;
        if (!Files.isDirectory(parent)) return null;
        Map<String, String> fresh = new java.util.concurrent.ConcurrentHashMap<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                fresh.merge(folderKey(n), n, FileRenamer::preferredName);
            }
        } catch (IOException | DirectoryIteratorException e) {
            return null;
        }
        DIR_INDEX.put(parent, fresh);
        DIR_INDEX_TS.put(parent, now);
        return fresh;
    }

    /** Remplace chaque dossier de {@code chemin} (tous les segments sauf le nom de fichier) par la variante déjà présente
     *  sur le disque, s'il y en a une. */
    static String resolveExistingDirs(Path rootDir, String chemin) {
        if (rootDir == null || chemin == null || chemin.indexOf('/') < 0) return chemin;
        String[] parts = chemin.split("/");
        StringBuilder out = new StringBuilder();
        Path cur = rootDir;
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            if (i < parts.length - 1 && cur != null) {
                Map<String, String> idx = dirIndex(cur);
                String found = idx == null ? null : idx.get(folderKey(seg));
                if (found != null && !found.equals(seg) && Files.isDirectory(cur.resolve(found))) seg = found;
                cur = idx == null ? null : cur.resolve(seg);   // dossier pas encore créé : rien plus bas
            }
            if (out.length() > 0) out.append('/');
            out.append(seg);
        }
        return out.toString();
    }

    /** Ajoute les dossiers tout juste créés aux index déjà en mémoire (sinon une variante serait recréée à côté
     *  pendant les 10 min de validité de l'index). */
    private static void rememberDirs(Path rootDir, Path dir) {
        Path root = rootDir.normalize();
        for (Path d = dir.normalize(); d != null && d.getParent() != null && d.startsWith(root) && !d.equals(root); d = d.getParent()) {
            Map<String, String> idx = DIR_INDEX.get(d.getParent());
            if (idx != null) idx.putIfAbsent(folderKey(d.getFileName().toString()), d.getFileName().toString());
        }
    }

    // ── Albums homonymes (idée du %aunique de beets, réécrite) ─────────────────
    // Deux albums DIFFÉRENTS d'un même artiste portant le même nom (« Peter Gabriel » 1977 et 1978, un single et l'album
    // du même nom…) finissaient dans un seul dossier : Plex/Navidrome et les lecteurs par dossier les mélangeaient. Un
    // fichier qui ARRIVE dans un dossier d'album déjà occupé par un autre groupe de parutions MusicBrainz va maintenant
    // dans « Album [année] » (ou [type], ou le début de l'identifiant si rien d'autre ne les distingue). Jamais pour un
    // fichier déjà rangé dans ce dossier (on ne coupe pas un dossier existant), ni quand les fichiers du dossier n'ont pas
    // d'identifiant (on ne sait pas). Même album (même groupe, autre édition) : même dossier, comme avant.

    /** Ce qu'on sait des albums d'un dossier (quelques fichiers lus) : groupes de parutions, années, types. */
    private record DirAlbums(Set<String> groups, Set<String> years, Set<String> types) {
        static DirAlbums empty() { return new DirAlbums(ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet()); }
    }
    private static final Map<Path, DirAlbums> DIR_ALBUMS = new ConcurrentHashMap<>();
    private static final Map<Path, Long> DIR_ALBUMS_TS = new ConcurrentHashMap<>();
    /** Fichiers lus au plus par dossier (≈ 1 s chacun sur MyBook), une fois toutes les 10 min. */
    private static final int ALBUM_SAMPLE = 3;
    private static final java.util.regex.Pattern DISC_DIR = java.util.regex.Pattern.compile("(?i)(disc|disque|cd)\\s*\\d+");

    static String uniqueAlbumFolder(Path fichier, Path rootDir, String chemin, TagInfo info) {
        if (fichier == null || rootDir == null || chemin == null || info == null || !Config.get().albumUniqueFolders()) return chemin;
        String rg = idKey(info.releaseGroupMbid);
        if (rg.isEmpty()) return chemin;
        String[] parts = chemin.split("/");
        if (parts.length < 2) return chemin;
        int albumIdx = parts.length - 2;
        if (albumIdx >= 1 && DISC_DIR.matcher(parts[albumIdx].trim()).matches()) albumIdx--;
        if (parts[albumIdx].equalsIgnoreCase("Compilations")) return chemin;
        Path albumDir = rootDir;
        for (int i = 0; i <= albumIdx; i++) albumDir = albumDir.resolve(parts[i]);
        albumDir = albumDir.toAbsolutePath().normalize();
        Path parent = fichier.toAbsolutePath().normalize().getParent();
        Path current = parent != null && parent.getFileName() != null && DISC_DIR.matcher(parent.getFileName().toString().trim()).matches()
                ? parent.getParent() : parent;
        if (albumDir.equals(current)) return chemin;   // déjà rangé là : on ne coupe pas un dossier existant
        DirAlbums there = albumsIn(albumDir);
        if (there.groups().isEmpty() || there.groups().contains(rg)) return chemin;
        String base = parts[albumIdx];
        for (String suffix : suffixes(info, there)) {
            String name = base + " [" + suffix + "]";
            Path cand = albumDir.resolveSibling(name);
            DirAlbums inCand = cand.equals(current) ? null : albumsIn(cand);
            if (inCand == null || inCand.groups().isEmpty() || inCand.groups().contains(rg)) {
                parts[albumIdx] = name;
                System.out.println("[OT] Album homonyme : « " + base + " » contient déjà un autre album → « " + name + " »");
                return String.join("/", parts);
            }
        }
        return chemin;
    }

    /** Distinctions possibles, la plus parlante d'abord, en écartant celles que l'album déjà là partage. */
    private static List<String> suffixes(TagInfo info, DirAlbums there) {
        List<String> out = new ArrayList<>();
        String year = yearOf(info);
        if (!year.isEmpty() && !there.years().contains(year)) out.add(year);
        String type = typeOf(info);
        if (!type.isEmpty() && !there.types().contains(type.toLowerCase(Locale.ROOT))) out.add(type);
        String rg = idKey(info.releaseGroupMbid);
        out.add(rg.substring(0, Math.min(8, rg.length())));
        return out;
    }

    private static String yearOf(TagInfo t) {
        for (String y : new String[]{t.originalYear, t.year}) {
            if (y != null && y.trim().length() >= 4 && y.trim().substring(0, 4).matches("\\d{4}")) return y.trim().substring(0, 4);
        }
        return "";
    }

    /** Premier type MusicBrainz (« single;live » → « Single »), lettres seulement. */
    private static String typeOf(TagInfo t) {
        String ty = t.releaseType == null ? "" : t.releaseType.split("[;,/]")[0].replaceAll("[^\\p{L} ]", "").trim();
        if (ty.isEmpty()) return "";
        return ty.length() <= 2 ? ty.toUpperCase(Locale.ROOT) : Character.toUpperCase(ty.charAt(0)) + ty.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String idKey(String id) { return id == null ? "" : id.trim().toLowerCase(Locale.ROOT); }

    /** Albums d'un dossier (et de ses sous-dossiers « Disc NN »), d'après quelques fichiers. Vide s'il n'existe pas. */
    private static DirAlbums albumsIn(Path dir) {
        long now = System.currentTimeMillis();
        DirAlbums known = DIR_ALBUMS.get(dir);
        Long ts = DIR_ALBUMS_TS.get(dir);
        if (known != null && ts != null && now - ts < DIR_INDEX_TTL_MS) return known;
        DirAlbums found = DirAlbums.empty();
        if (Files.isDirectory(dir)) {
            List<Path> audio = new ArrayList<>();
            List<Path> discs = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path p : ds) {
                    String n = p.getFileName().toString();
                    if (n.startsWith("._")) continue;
                    if (AUDIO_EXT.matcher(n).find()) audio.add(p);
                    else if (DISC_DIR.matcher(n.trim()).matches()) discs.add(p);
                }
            } catch (IOException | DirectoryIteratorException e) { /* illisible : rien de connu */ }
            for (Path d : discs) {
                if (audio.size() >= ALBUM_SAMPLE) break;
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(d)) {
                    for (Path p : ds) {
                        String n = p.getFileName().toString();
                        if (!n.startsWith("._") && AUDIO_EXT.matcher(n).find()) audio.add(p);
                    }
                } catch (IOException | DirectoryIteratorException e) { /* idem */ }
            }
            audio.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path p : audio.subList(0, Math.min(ALBUM_SAMPLE, audio.size()))) {
                try { add(found, TagReader.read(p.toFile())); } catch (Exception e) { /* fichier illisible */ }
            }
        }
        DIR_ALBUMS.put(dir, found);
        DIR_ALBUMS_TS.put(dir, now);
        return found;
    }

    private static void add(DirAlbums a, TagInfo t) {
        if (t == null || idKey(t.releaseGroupMbid).isEmpty()) return;
        a.groups().add(idKey(t.releaseGroupMbid));
        String y = yearOf(t);
        if (!y.isEmpty()) a.years().add(y);
        String ty = typeOf(t);
        if (!ty.isEmpty()) a.types().add(ty.toLowerCase(Locale.ROOT));
    }

    /** Le fichier vient d'arriver dans {@code dir} : son album compte pour les suivants (sans relire le dossier). */
    private static void rememberAlbum(Path dir, TagInfo info) {
        if (dir == null || info == null) return;
        Path d = dir.toAbsolutePath().normalize();
        if (d.getFileName() != null && DISC_DIR.matcher(d.getFileName().toString().trim()).matches() && d.getParent() != null) d = d.getParent();
        DirAlbums known = DIR_ALBUMS.get(d);
        if (known != null) add(known, info);
    }

    /** Pour les tests : oublie ce qui a été lu. */
    static void forgetAlbums() { DIR_ALBUMS.clear(); DIR_ALBUMS_TS.clear(); }

    /** Pour les tests : {@code dir} contient un fichier de cet album (sans lire le disque). */
    static void knowAlbum(Path dir, TagInfo t) {
        Path d = dir.toAbsolutePath().normalize();
        add(DIR_ALBUMS.computeIfAbsent(d, k -> DirAlbums.empty()), t);
        DIR_ALBUMS_TS.put(d, System.currentTimeMillis());
    }

    // ── Évaluation JavaScript (Nashorn) ───────────────────────────────────────

    private synchronized String evaluate(int maskIndex, TagInfo info) {
        if (maskIndex < 0 || maskIndex >= expressions.size()) return "";
        String expr = expressions.get(maskIndex);

        if (engine != null) {
            return evalWithNashorn(expr, info);
        } else {
            return evalSimple(expr, info); // fallback si Nashorn indisponible
        }
    }

    private String evalWithNashorn(String expr, TagInfo info) {
        try {
            bindVariables(info);
            Object result = engine.eval(expr);
            String path = result != null ? result.toString() : "";
            return sanitizePath(path);
        } catch (Exception e) {
            return evalSimple(expr, info);
        }
    }

    private void bindVariables(TagInfo info) {
        // Variables nommées exactement comme dans les masques Jaikoz
        engine.put("title",           safe(info.title));
        engine.put("artist",          safe(info.artist));
        engine.put("albumartist",     safe(info.albumArtist.isEmpty() ? info.artist : info.albumArtist));
        engine.put("album",           safe(info.album));
        engine.put("trackno",         safe(info.track));
        engine.put("tracktotal",      safe(info.trackTotal));
        engine.put("discno",          safe(info.discNo));
        engine.put("albumyear",       safe(info.year));
        engine.put("genre",           safe(info.genre));
        engine.put("composer",        safe(info.composer));
        engine.put("conductor",       safe(info.conductor));
        engine.put("performer",       safe(info.performers));
        engine.put("remixer",         safe(info.remixer));
        // overallWork prime sur work (mouvement d'une œuvre parente vs pièce autonome) — même
        // logique que ClassicalDisplay.summarize(), voir son commentaire pour le détail des champs.
        engine.put("work",            safe(info.overallWork.isBlank() ? info.work : info.overallWork));
        engine.put("movement",        safe(info.titleMovement.isBlank() ? info.movement : info.titleMovement));
        engine.put("movementno",      safe(info.movementNo));
        engine.put("opus",            safe(info.opus.isBlank() ? info.classicalCatalog : info.opus));
        engine.put("classicalcatalog",safe(info.classicalCatalog));
        engine.put("artistsort",      safe(info.artistSort));
        engine.put("albumartistsort", safe(info.albumArtistSort));
        engine.put("mb_comment",      safe(info.comment));
        engine.put("mbreleaseid",        safe(info.releaseMbid));
        engine.put("mbrecordingid",      safe(info.recordingMbid));
        engine.put("mbreleaseartistid",  safe(info.artistMbid));
        engine.put("mbartistid",         safe(info.artistMbid));
        engine.put("mbreleasegroupid",   safe(info.releaseGroupMbid));
        engine.put("isclassical",     info.isClassical);
        engine.put("iscompilation",   info.isCompilation);
        engine.put("ishd",            info.isHD);
        engine.put("isgreatesthits",  "0");

        // disctotal comme nombre pour que ifmultidisc(value) fonctionne
        int dt = 0;
        try { dt = Integer.parseInt(info.discTotal); } catch (NumberFormatException e) {}
        engine.put("disctotal", dt);

        // Tableaux multi-valeurs (vides pour l'instant — future Phase 5)
        engine.put("artists_index",       new String[]{});
        engine.put("albumartists_index",  new String[]{});
        engine.put("composersort_index",  new String[]{});
        engine.put("mb_track_title",      safe(info.title));
        engine.put("discogs_title",       "");

        // Sort names utilisés dans les masques avancés
        engine.put("albumartistssort",   safe(info.albumArtistSort));
        engine.put("artistssort",        safe(info.artistSort));
        engine.put("albumartists",       safe(info.albumArtist));
        engine.put("albumartistsort",    safe(info.albumArtistSort));
        engine.put("artists",            safe(info.artist));
    }

    // ── Fallback sans JS — simple substitution ────────────────────────────────

    private String evalSimple(String expr, TagInfo info) {
        // Fallback minimal : extraire le pattern {ARTIST}/{ALBUM}/{TRACK} - {TITLE}
        String albumArtistOrArtist = info.albumArtist.isEmpty() ? info.artist : info.albumArtist;
        return sanitizePath(
            sanitize(albumArtistOrArtist) + "/" +
            sanitize(info.album) + "/" +
            pad(info.track) + " - " + sanitize(info.title)
        );
    }

    // ── Utilitaires chemin ────────────────────────────────────────────────────

    private String sanitizePath(String path) {
        if (path == null || path.isBlank()) return "_";
        // Sanitize chaque segment séparément
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String s = sanitize(part);
            if (!s.isBlank()) {
                if (sb.length() > 0) sb.append('/');
                sb.append(s);
            }
        }
        return sb.toString().replaceAll("/+", "/").replaceAll("^/|/$", "");
    }

    private static final java.util.regex.Pattern AUDIO_EXT =
            java.util.regex.Pattern.compile("(?i)\\.(mp3|flac|m4a|aac|ogg|opus|wav|wma|aiff|ape|wv)$");

    // Limite volontairement généreuse mais sûre pour un segment de chemin (dossier ou nom de
    // fichier avant extension) — jaudiotagger (AudioFileWriter.write()) crée un fichier temporaire
    // nommé d'après le nom de fichier d'origine + ".tmp" DANS LE MÊME DOSSIER ; au-delà de la
    // limite du système de fichiers (255 octets sur ext4, souvent moins sur exFAT/NTFS/CIFS via
    // FUSE), cette création échoue et jaudiotagger plante avec un NullPointerException cryptique au
    // lieu de son repli prévu (voir TagWriter.translateKnownJaudiotaggerBug() pour le détail du bug
    // tiers) — un titre/artiste/album réel dépasse très rarement 180 caractères, donc tronquer ici
    // n'affecte en pratique que les cas déjà à risque.
    static final int MAX_SEGMENT_LENGTH = 180; // package-privé : réutilisé par TagWriter.translateKnownJaudiotaggerBug()

    // Écart trouvé vs SongKong (analyse du jar décompilé, 2026-09-18) : SongKong mesure sa propre
    // limite de segment en OCTETS UTF-8 (getBytes(UTF_8).length), pas en caractères — la vraie
    // limite du système de fichiers (255 octets sur ext4) EST en octets. MAX_SEGMENT_LENGTH
    // ci-dessus tronque à 180 CARACTÈRES, qui ne protège plus une fois qu'on dépasse ~1,4 octet/
    // caractère en moyenne — exactement le cas d'un texte français riche en accents (chaque
    // caractère accentué encode sur 2 octets en UTF-8), le type de contenu le plus fréquent ici.
    private static final int MAX_SEGMENT_BYTES = 255;

    /** Tronque {@code s} pour ne jamais dépasser {@code maxBytes} une fois encodé en UTF-8, sans
     *  jamais couper une séquence multi-octets au milieu (ce qui produirait un caractère de
     *  remplacement "�" illisible plutôt qu'un nom simplement plus court). Coupe caractère par
     *  caractère (pas point de code — un émoji/caractère combiné coupé au milieu resterait un
     *  nom de fichier moche mais valide, pas un vrai risque comme une coupure d'octet UTF-8). */
    private static String truncateToUtf8Bytes(String s, int maxBytes) {
        if (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxBytes) return s;
        int bytes = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int charBytes = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes + charBytes > maxBytes) break;
            sb.append(c);
            bytes += charBytes;
        }
        return sb.toString().trim();
    }

    private String sanitize(String s) {
        if (s == null || s.isBlank()) return "";
        // Retirer l'extension audio si le tag la contient (ex: title="Song.mp3")
        s = AUDIO_EXT.matcher(s.trim()).replaceAll("");
        // Octet nul : un tag corrompu (mauvais encodage, script utilisateur buggé) peut en
        // contenir un ; Path.of()/Paths.get() lève InvalidPathException dessus, non rattrapée
        // ici — voir docs/files/04-COMPARAISON-PICARD-ONETAGGER.md (OneTagger issue #157).
        s = s.replace("\u0000", "");
        String cleaned = s.trim()
                // Normalise l'espacement autour de ':' AVANT sa neutralisation ci-dessous — sinon
                // "Britten : X" et "Britten: X" (même album, juste un espace en trop avant les
                // deux-points selon la source qui a fourni le tag — tag existant vs SongRec vs
                // MusicBrainz) produisent deux segments de chemin différents ("Britten _ X" vs
                // "Britten_ X"), fragmentant un même album en plusieurs dossiers — repéré en direct
                // 2026-08-26 sur "Robert Cohen/Britten : Cello Suites" (3 dossiers pour un seul
                // album).
                .replaceAll("\\s*:\\s*", ": ")
                // "/" ajouté (2026-09-01) : ce sanitizer traite UN SEUL segment de chemin — un "/" de
                // contenu (medley, voir safe() plus bas) y est tout aussi illégitime que "\"/":"/"*.
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.{2,}", ".")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.length() > MAX_SEGMENT_LENGTH) cleaned = cleaned.substring(0, MAX_SEGMENT_LENGTH).trim();
        // Second passage en octets UTF-8 : le cap en caractères ci-dessus ne suffit plus dès qu'un
        // segment est riche en caractères accentués (voir MAX_SEGMENT_BYTES) — sans effet sur le
        // cas courant déjà couvert par les 180 caractères.
        return windowsSafeSegment(truncateToUtf8Bytes(cleaned, MAX_SEGMENT_BYTES));
    }

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");

    /** Windows limite un chemin complet à 260 caractères (MAX_PATH) : au-delà, déplacer/créer le fichier échoue. On
     *  raccourcit le NOM DU FICHIER (dernier segment) pour rester sous 255, en gardant de la place pour « (nn) » et
     *  l'extension. Sans effet hors Windows ou si le chemin tient déjà. */
    static String capPathLength(String rootDir, String chemin, String ext, boolean windows) {
        if (!windows) return chemin;
        int budget = 255 - rootDir.length() - 1 - ext.length() - 6;
        if (chemin.length() <= budget) return chemin;
        int slash = chemin.lastIndexOf('/');
        String dir = slash >= 0 ? chemin.substring(0, slash + 1) : "";
        String file = chemin.substring(slash + 1);
        int fileBudget = Math.max(12, budget - dir.length());
        if (file.length() <= fileBudget) return chemin;
        return dir + file.substring(0, fileBudget).trim();
    }

    private static final java.util.regex.Pattern WINDOWS_RESERVED =java.util.regex.Pattern.compile(
            "(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$");

    /** Règles NTFS appliquées sur TOUS les systèmes (une bibliothèque se copie souvent vers/depuis Windows) :
     *  caractères de contrôle supprimés ; point ou espace final retiré (Windows les supprime en silence, d'où des
     *  dossiers « Album. » introuvables ou en double) ; nom réservé (CON, PRN, AUX, NUL, COM1-9, LPT1-9, avec ou sans
     *  extension) préfixé d'un « _ ». Reste un nom valide partout. */
    static String windowsSafeSegment(String s) {
        // Sous Linux/macOS, comportement INCHANGÉ (un dossier « Dr. » ou « Con » y est valide, et renommer une
        // bibliothèque existante n'aurait aucune raison d'être). Actif sous Windows, ou si la bibliothèque est
        // partagée avec Windows et que « rename.windows_safe_names=true » est réglé.
        if (!IS_WINDOWS && !Config.get().bool("rename.windows_safe_names", false)) return s == null ? "" : s;
        return windowsSafeSegmentForce(s);
    }

    /** Applique toujours les règles NTFS (testable sur n'importe quel système). */
    static String windowsSafeSegmentForce(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\x00-\\x1F\\x7F]", "");
        t = t.replaceAll("[. ]+$", "");
        if (WINDOWS_RESERVED.matcher(t).matches()) t = "_" + t;
        return t;
    }

    private String pad(String track) {
        if (track == null || track.isBlank()) return "";
        try { return String.format("%02d", Integer.parseInt(track.trim())); }
        catch (NumberFormatException e) { return track.trim(); }
    }

    /** Neutralise "/" (et "\") AVANT que la valeur n'entre dans le moteur Nashorn — ce champ est du
     *  CONTENU (titre, artiste…), jamais un séparateur de dossier ; ce rôle est réservé aux "/"
     *  littéraux du masque JS lui-même (ex. albumartist + "/" + album + "/" + title). Sans ça, un
     *  titre medley MusicBrainz légitime contenant "/" (ex. "Heroic Ewok / The Fleet Goes Into
     *  Hyperspace (Return of the Jedi)") survit jusqu'à sanitizePath(), qui scinde la chaîne PLEINE
     *  sur "/" sans distinguer un vrai séparateur d'un "/" de contenu — créant un dossier
     *  supplémentaire imprévu par piste concernée. Repéré en direct 2026-09-01 sur "Star Wars
     *  Trilogy: The Original Soundtrack Anthology" (John Williams) : un medley à deux "/" avait même
     *  créé 2 niveaux de dossiers imbriqués. */
    private String safe(String s) {
        return s == null ? "" : s.replace('/', '_').replace('\\', '_');
    }

    /**
     * Déplace un fichier "brut" (sans masque, nom d'origine conservé) vers un dossier — utilisé
     * pour isoler les fichiers non tagués (SKIPPED/ERROR) hors de la bibliothèque organisée.
     * Mêmes garanties de collision ((2), (3)…) et de déplacement cross-device que {@link #rename}.
     */
    public static Path moveToFolder(Path fichier, Path targetFolder) throws IOException {
        Files.createDirectories(targetFolder);
        String nom  = fichier.getFileName().toString();
        int dot      = nom.lastIndexOf('.');
        String ext   = dot > 0 ? nom.substring(dot) : "";
        String stem  = dot > 0 ? nom.substring(0, dot) : nom;

        Path cible = targetFolder.resolve(nom).normalize();
        if (cible.equals(fichier.toAbsolutePath().normalize())) return null;

        synchronized (lockFor(cible)) {
            // Fichier IDENTIQUE (même taille, mêmes octets) déjà présent à la destination : le déplacer créerait un
            // doublon « nom (2) » — on ne touche à rien. L'appelant garde le chemin d'origine (retour null).
            if (Files.isRegularFile(cible) && Files.isRegularFile(fichier)
                    && Files.size(cible) == Files.size(fichier) && Files.mismatch(cible, fichier) == -1L) {
                return null;
            }
            if (Files.exists(cible)) {
                int n = 2;
                do {
                    cible = targetFolder.resolve(stem + " (" + n++ + ")" + ext).normalize();
                    // Même bug que celui corrigé dans rename() le 2026-08-01 (voir son commentaire
                    // ligne ~167) : moveToFolder() partage exactement la même boucle de résolution
                    // de collision, et sert au même genre de ré-exécution répétée — un fichier déjà
                    // en quarantaine (SKIPPED/ERROR, ou déplacement durée incohérente) qui se
                    // retrouve rescanné retombe ici avec fichier == sa propre cible candidate ; sans
                    // ce contrôle, Files.exists(cible) reste vrai (c'est le fichier lui-même), la
                    // boucle continue au suffixe suivant et "déplace" (2) en (3) à chaque nouveau
                    // passage, sans jamais rien corriger.
                    if (cible.equals(fichier.toAbsolutePath().normalize())) return null;
                } while (Files.exists(cible) && n < 100);
                if (Files.exists(cible))
                    throw new IOException("Impossible de déplacer '" + nom
                            + "' : 98 fichiers en collision existent déjà.");
            }

            moveFile(fichier, cible);
            // moveMatchingLrc()/moveLocalCoverIfPresent() manquaient ici (2026-09-05, repéré en
            // direct : des .lrc orphelins datés d'APRÈS le correctif du 2026-08-13 sur rename(),
            // retrouvés dans /mnt/Music à côté de RIEN — leur audio associé introuvable au même
            // nom). Cette méthode déplace aussi des fichiers déjà tagués (durée incohérente, non
            // identifié re-quarantainé…) qui peuvent très bien avoir un .lrc/une pochette locale
            // écrits lors d'un passage précédent — même besoin que rename(), simplement oublié ici
            // lors de l'ajout initial du suivi.
            moveMatchingLrc(fichier, nom, cible);
            moveLocalCoverIfPresent(fichier.getParent(), cible.getParent());
        }
        return cible;
    }

    /**
     * Renomme un fichier dans SON PROPRE dossier (contrairement à {@link #moveToFolder}, qui
     * change de dossier mais garde le nom) — utilisé pour nettoyer le nom d'un fichier "Non
     * identifié" (retirer un préfixe d'identifiant de catalogue, etc.) sans le déplacer. Mêmes
     * garanties de collision ((2), (3)…) que {@link #rename}/{@link #moveToFolder}.
     * @return le nouveau chemin, ou {@code null} si {@code newStem} donne le même nom qu'actuellement.
     */
    public static Path renameInPlace(Path fichier, String newStem) throws IOException {
        Path parent = fichier.getParent();
        String nom  = fichier.getFileName().toString();
        int dot      = nom.lastIndexOf('.');
        String ext   = dot > 0 ? nom.substring(dot) : "";
        String stem  = dot > 0 ? nom.substring(0, dot) : nom;
        if (newStem.isBlank() || newStem.equals(stem)) return null;

        Path cible = parent.resolve(newStem + ext).normalize();
        if (cible.equals(fichier.toAbsolutePath().normalize())) return null;

        synchronized (lockFor(cible)) {
            if (Files.exists(cible)) {
                int n = 2;
                do {
                    cible = parent.resolve(newStem + " (" + n++ + ")" + ext).normalize();
                    // Même garde que rename()/moveToFolder() (voir leurs commentaires) : si le
                    // candidat de collision retombe sur le fichier lui-même, rien à faire.
                    if (cible.equals(fichier.toAbsolutePath().normalize())) return null;
                } while (Files.exists(cible) && n < 100);
                if (Files.exists(cible))
                    throw new IOException("Impossible de renommer '" + nom
                            + "' : 98 fichiers en collision existent déjà.");
            }

            moveFile(fichier, cible);
            moveMatchingLrc(fichier, nom, cible); // même besoin que rename()/moveToFolder(), voir leurs commentaires
        }
        return cible;
    }

    // ── Déplacement de fichier ────────────────────────────────────────────────

    /**
     * Point de passage unique de {@link #rename}/{@link #moveToFolder}/{@link #renameInPlace} —
     * volontairement le seul endroit où brancher {@link PlaylistSync#onFileMoved} plutôt que de le
     * dupliquer aux 3 sites d'appel : garantit qu'un futur 4e appelant de moveFile() hérite de la
     * synchronisation des playlists sans action supplémentaire.
     */
    // Package-privé (pas private) : réutilisé par TrashHelper pour son repli local — voir son
    // commentaire de classe pour le pourquoi (Desktop.moveToTrash() indisponible sur cette machine).
    static void moveFile(Path src, Path dst) throws IOException {
        moveFile(src, dst, CROSS_DEVICE_COPY_LIMIT);
    }

    /** Variante avec sémaphore explicite — voir TRASH_MOVE_LIMIT ci-dessus pour le pourquoi (isoler
     *  TrashHelper de la file d'attente du pipeline de renommage automatique). */
    static void moveFile(Path src, Path dst, java.util.concurrent.Semaphore crossDeviceLimit) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // NAS (NFS/SMB) ou disque cross-device : fallback copy+delete sécurisé. Coûteux en I/O
            // disque (contrairement au rename same-device ci-dessus, quasi-instantané) — throttlé
            // via CROSS_DEVICE_COPY_LIMIT (voir son commentaire) pour éviter que plusieurs threads
            // ne fassent toutes converger leurs copies en même temps sur un même disque mécanique
            // de destination.
            try {
                crossDeviceLimit.acquire();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Déplacement cross-device interrompu : " + src, ie);
            }
            // Visibilité (2026-09-19) : trouvé en direct via jstack qu'une SEULE copie cross-device
            // bloquée (thread RUNNABLE dans Files.copy()/directCopy0, 17+ minutes, sans la moindre
            // erreur ni ligne de log) suffit à geler TOUT le pipeline d'enregistrement — un seul
            // permis sur CROSS_DEVICE_COPY_LIMIT (volontaire, voir son commentaire), donc chaque
            // thread SaveWorker suivant reste juste parqué sur crossDeviceLimit.acquire() sans
          // qu'AUCUNE trace n'indique où ni pourquoi (716 fichiers accumulés, zéro "Enregistré",
            // seul un jstack a permis de trouver le vrai coupable). Java ne peut pas interrompre
            // proprement un Files.copy() natif déjà en cours (pas de vrai fix possible côté
            // annulation ici) — ce garde-fou n'empêche donc pas un futur blocage, mais le rend enfin
            // VISIBLE dans le journal normal plutôt que de nécessiter un jstack manuel à chaque fois.
            final java.util.concurrent.atomic.AtomicBoolean stillCopying = new java.util.concurrent.atomic.AtomicBoolean(true);
            final long copyStartMs = System.currentTimeMillis();
            Thread watchdog = new Thread(() -> {
                try { Thread.sleep(60_000); } catch (InterruptedException ignored) { return; }
                if (stillCopying.get()) {
                    System.out.println("[OT] ⚠ Copie cross-device bloquée depuis plus de 60s (src="
                            + src + ", dst=" + dst + ") — le pipeline d'enregistrement est gelé "
                            + "derrière elle (CROSS_DEVICE_COPY_LIMIT=1 permis). Probable contention "
                            + "disque/montage lent, pas un bug applicatif — voir si le disque de "
                            + "destination répond normalement.");
                }
            }, "cross-device-copy-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            try {
                long srcSize = Files.size(src);
                // PAS de COPY_ATTRIBUTES : sur un point de montage FUSE (ex. pool mergerfs monté
                // avec user_id/group_id figés), tenter de préserver dates/permissions/propriétaire
                // peut échouer avec EPERM ("Opération non permise") même quand la copie des DONNÉES
                // elle-même réussirait sans problème — confirmé en reproduisant l'appel exact hors
                // de l'appli sur le pool réel de l'utilisateur (même FileSystemException, même
                // message, que Files.copy retire COPY_ATTRIBUTES et l'échec disparaît). Ces
                // attributs filesystem n'ont de toute façon aucune importance pour un déplacement de
                // bibliothèque : seuls les tags audio (déjà écrits séparément) comptent.
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                long dstSize = Files.size(dst);
                if (dstSize != srcSize) {
                    Files.deleteIfExists(dst);
                    throw new IOException("Copie incomplète (src=" + srcSize
                            + " dst=" + dstSize + ") — fichier source conservé : " + src);
                }
                Files.delete(src);
            } finally {
                stillCopying.set(false);
                watchdog.interrupt();
                long elapsedMs = System.currentTimeMillis() - copyStartMs;
                if (elapsedMs > 60_000) {
                    System.out.println("[OT] Copie cross-device terminée après " + (elapsedMs / 1000)
                            + "s (anormalement long) : " + src);
                }
                crossDeviceLimit.release();
            }
        }
        PlaylistSync.onFileMoved(src, dst);
        SaveJournal.moved(src, dst);   // pour « Annuler un enregistrement » (remettre le fichier à son ancienne place)
    }

    // ── Nettoyage des dossiers vides ──────────────────────────────────────────

    /** @return le nombre de dossiers effectivement supprimés (remontée des ancêtres arrêtée dès
     *  qu'un dossier contient autre chose qu'un résidu supprimable — voir {@link #isDeletableLeftover}). */
    public static int deleteEmptyAncestors(Path sourceDir, Path stopAt) {
        int removed = 0;
        Path dir = sourceDir;
        while (dir != null && !dir.equals(stopAt)) {
            if (!Files.isDirectory(dir)) { dir = dir.getParent(); continue; }
            try (Stream<Path> listing = Files.list(dir)) {
                List<Path> entries = listing.toList();
                if (!entries.stream().allMatch(FileRenamer::isDeletableLeftover)) break;
                for (Path leftover : entries) Files.deleteIfExists(leftover);
                Files.delete(dir);
                removed++;
            } catch (IOException e) { break; }
            dir = dir.getParent();
        }
        return removed;
    }

    /** Vrai si {@code p} est un résidu que le taguage peut avoir laissé derrière lui une fois
     *  toutes les pistes déplacées — pochette locale (folder.jpg, cover.jpg…, y compris le nom
     *  configuré via cover.filename), journal de session ({@code opentagger_*.log}, voir
     *  CorrectionLog), ou résidu AppleDouble macOS ({@code ._nomdufichier}, un doublon de métadonnées
     *  Finder sans rapport avec l'audio réel — laissé derrière par AudioScanner, qui ignore déjà
     *  tout fichier commençant par un point, donc jamais déplacé avec la piste d'origine) — jamais
     *  un sous-dossier ni un fichier réellement inconnu, pour ne jamais supprimer un dossier qui
     *  contient encore quelque chose de réel. */
    private static boolean isDeletableLeftover(Path p) {
        if (Files.isDirectory(p)) return false;
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        // Une pochette locale n'atteint ce point QUE si moveLocalCoverIfPresent() l'a déjà transférée
        // vers la nouvelle destination (appelé à chaque rename(), avant que ce nettoyage n'intervienne)
        // — ce qui restait ici est donc un doublon réel, jamais la seule copie existante.
        if (localCoverCandidateNames().contains(name)) return true;
        if (name.startsWith("opentagger_") && name.endsWith(".log")) return true;
        if (name.startsWith("._")) return true;
        // Résidus système/tiers bien connus (liste SongKong delete_files.txt, écart trouvé en
        // audit 2026-09-18) : Thumbs.db/desktop.ini (Windows, fréquents sur les dossiers réseau
        // partagés), cddbinfo.txt (résidu de ripper CD), AMGReport.log (rapport SongKong/AMG). PDF/
        // image génériques volontairement PAS ajoutés ici : contrairement à Thumbs.db, un PDF ou une
        // image dans un dossier d'album peut être un vrai livret voulu par l'utilisateur, pas du
        // résidu — cohérent avec la préférence déjà établie de rester non-destructif face au doute.
        return name.equals("thumbs.db") || name.equals("desktop.ini")
            || name.equals("cddbinfo.txt") || name.equals("amgreport.log");
    }

    // ── CLI ───────────────────────────────────────────────────────────────────

    public void printMaskList() {
        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║  Masques de renommage disponibles            ║");
        System.out.println("╠══════════════════════════════════════════════╣");
        for (int i = 0; i < maskCount(); i++) {
            System.out.printf("║  [%2d] %s%n", i, maskLabel(i));
            System.out.println("║");
        }
        System.out.println("║  [  ] [Entrée] Ne pas renommer               ║");
        System.out.println("╚══════════════════════════════════════════════╝");
    }
}
