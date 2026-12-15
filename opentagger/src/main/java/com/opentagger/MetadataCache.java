package com.opentagger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Cache SQLite local — équivalent de la base Apache Derby de Jaikoz.
 *
 * Tables TTL (expiration configurable) :
 *  - recordings(query_hash, json, ts) — réponses MB Recording Search
 *  - lookups(mbid, json, ts)           — réponses MB Recording Lookup, releases ("release:xxx"),
 *                                         et depuis 2026-07-09 les réponses JSON Discogs/Last.fm/
 *                                         FanArt.tv (clé générique, pas seulement des MBID malgré
 *                                         le nom de colonne historique)
 *  - image_cache(key, ext, bytes, ts)  — pochettes CAA/FanArt.tv/podcasts (2026-07-09, façon
 *                                         Picard : un seul cache réseau pour tout, pas juste MB)
 *
 * Tables permanentes (historique personnel, jamais purgées) :
 *  - tagging_history(mbid, artist, title, album, year, json, ts)
 *      Équivalent du Derby 726 Mo de Jaikoz : stocke le TagInfo final
 *      (après corrections manuelles) pour chaque morceau jamais tagué.
 *  - file_history(path, mbid, ts)
 *      Mémorise quel MBID a été appliqué à chaque chemin de fichier.
 *
 * Tables de traçabilité :
 *  - corrections(path, field, old, new, ts) — historique des corrections
 */
public class MetadataCache implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MetadataCache.class.getName());

    private static final String DB_DIR  = System.getProperty("user.home") + "/.opentagger";
    private static final String DB_PATH = DB_DIR + "/cache.db";

    // TTL configurable — s'applique uniquement aux tables recordings/lookups
    private final long ttlMs;

    private Connection conn;
    private final ObjectMapper mapper = new ObjectMapper();

    public MetadataCache() {
        int days = Config.get().num("musicbrainz.cache_days", 30);
        this.ttlMs = (long) days * 86_400_000L;
        init();
    }

    private void init() {
        try {
            Path dir = Paths.get(DB_DIR);
            if (!Files.exists(dir)) Files.createDirectories(dir);

            // SQLite via JDBC (pilote livré dans le fat JAR)
            conn = DriverManager.getConnection("jdbc:sqlite:" + DB_PATH);
            conn.setAutoCommit(true);
            try (Statement st = conn.createStatement()) {
                // WAL mode : permet les lectures concurrentes pendant les écritures
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                // Chaque worker ouvre sa propre connexion (synchronized ne protège que sa
                // propre instance) — sans busy_timeout, un accès concurrent depuis une autre
                // connexion échoue immédiatement en SQLITE_BUSY au lieu d'attendre son tour.
                // 5000 → 20000 (2026-07-28) : un échec ici n'est pas fatal (juste un warning, voir
                // recordFileTagging()/saveTaggingHistory()) mais fait retomber silencieusement un
                // fichier pourtant bien taggé en PENDING au prochain scan — observé en direct sur
                // cette machine (plusieurs autres services partagent les mêmes disques physiques,
                // voir la note mémoire sur la contention disque partagée) : des dizaines
                // d'avertissements SQLITE_BUSY sur un seul run de sauvegarde malgré les 5s déjà
                // accordées. Un délai plus généreux coûte au pire quelques secondes d'attente
                // occasionnelles, largement préférable à perdre ce suivi.
                st.execute("PRAGMA busy_timeout=20000");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS recordings (
                        query_hash TEXT PRIMARY KEY,
                        json       TEXT NOT NULL,
                        ts         INTEGER NOT NULL
                    )""");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS lookups (
                        mbid TEXT PRIMARY KEY,
                        json TEXT NOT NULL,
                        ts   INTEGER NOT NULL
                    )""");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS corrections (
                        id        INTEGER PRIMARY KEY AUTOINCREMENT,
                        path      TEXT    NOT NULL,
                        field     TEXT    NOT NULL,
                        old_value TEXT,
                        new_value TEXT,
                        ts        INTEGER NOT NULL
                    )""");
                st.execute("CREATE INDEX IF NOT EXISTS idx_corr_path ON corrections(path)");
                // ── Undo persistant (2026-08-16, demande utilisateur — écart réel constaté face à
                // SongKong : UndoManager était 100% en mémoire, perdu au moindre redémarrage). Log
                // append-only borné (voir pruneUndoHistory) des éditions manuelles (DetailPanel),
                // rejoué au démarrage dans UndoManager.undoStack via résolution path→FileEntry vivant
                // dans la session courante — un fichier absent de cette session (dossier fermé,
                // renommé depuis) est silencieusement ignoré au rechargement plutôt que de planter.
                st.execute("""
                    CREATE TABLE IF NOT EXISTS undo_history (
                        id          INTEGER PRIMARY KEY AUTOINCREMENT,
                        path        TEXT    NOT NULL,
                        description TEXT    NOT NULL,
                        before_json TEXT    NOT NULL,
                        after_json  TEXT    NOT NULL,
                        ts          INTEGER NOT NULL
                    )""");
                st.execute("CREATE INDEX IF NOT EXISTS idx_undo_ts ON undo_history(ts)");
                // ── Historique personnel permanent (équivalent Derby 726 Mo) ─
                st.execute("""
                    CREATE TABLE IF NOT EXISTS tagging_history (
                        mbid   TEXT PRIMARY KEY,
                        artist TEXT,
                        title  TEXT,
                        album  TEXT,
                        year   TEXT,
                        json   TEXT NOT NULL,
                        ts     INTEGER NOT NULL
                    )""");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS file_history (
                        path          TEXT PRIMARY KEY,
                        mbid          TEXT,
                        ts            INTEGER NOT NULL,
                        identified_by TEXT    DEFAULT 'text'
                    )""");
                // Migration silencieuse pour les bases existantes (SQLite ALTER TABLE)
                try { st.execute("ALTER TABLE file_history ADD COLUMN identified_by TEXT DEFAULT 'text'"); }
                catch (SQLException ignored) { /* colonne déjà présente */ }
                // Sans cet index, loadTaggedPaths() ("WHERE mbid IS NOT NULL AND mbid != ''") force
                // un parcours complet de TOUTE la table à chaque scan — sur un historique accumulé
                // sur des années (des centaines de milliers de lignes), constaté en direct 2026-07-28
                // via jstack : plus de 5 minutes passées dans NativeDB.step() pour cette seule
                // requête, retardant d'autant l'affichage du statut "Tagué" de chaque fichier au
                // scan. Même raison que idx_hist_ts un peu plus bas pour tagging_history.
                st.execute("CREATE INDEX IF NOT EXISTS idx_filehistory_mbid ON file_history(mbid)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_hist_artist ON tagging_history(artist)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_hist_title  ON tagging_history(title)");
                // Sans cet index, "ORDER BY ts DESC LIMIT 5000" (queryHistory) force un tri complet
                // de TOUTE la table avant de garder les 5000 dernières lignes — sur un historique
                // accumulé sur des années (jamais purgé), ce tri pouvait prendre plusieurs minutes.
                // Constaté en direct : gelait tout l'EDT (pas seulement HistoryDialog) puisque
                // l'appel se fait sur le thread Swing, voir HistoryDialog.loadAll().
                st.execute("CREATE INDEX IF NOT EXISTS idx_hist_ts ON tagging_history(ts)");
                // ── Cache du scan (relecture des tags) ──────────────────────
                // Évite de rappeler AudioFileIO.read() (lecture disque + parsing complet) pour un
                // fichier déjà scanné dont ni la taille ni la date de modification n'ont changé
                // depuis — la même heuristique que make/rsync. json = le TagInfo tel que lu par
                // readTags() lui-même (pas une approximation venant d'un autre pipeline comme
                // tagging_history), donc aucun risque de divergence avec ce qu'un vrai reread
                // afficherait.
                st.execute("""
                    CREATE TABLE IF NOT EXISTS scan_cache (
                        path  TEXT    PRIMARY KEY,
                        mtime INTEGER NOT NULL,
                        size  INTEGER NOT NULL,
                        json  TEXT    NOT NULL,
                        ts    INTEGER NOT NULL
                    )""");
                // ── Cache réseau générique (façon Picard : QNetworkDiskCache met en cache TOUT
                // appel réseau uniformément) — Discogs/Last.fm/FanArt.tv/Cover Art Archive
                // n'étaient jamais mis en cache jusqu'ici, contrairement à MusicBrainz
                // (recordings/lookups ci-dessus) : chaque piste d'un même album refaisait un appel
                // réseau identique pour le même genre/pochette. `lookups` sert déjà de cache
                // générique clé→JSON (voir les clés "release:xxx" utilisées par les workers
                // d'albums) — réutilisé tel quel pour les réponses texte de ces 4 fournisseurs
                // (clés "discogs:"/"lastfm:"/"fanart:"). Les pochettes (binaire) ont besoin d'une
                // table à part, BLOB au lieu de TEXT.
                // Identifications faites mais PAS ENCORE enregistrées sur le disque : sans cette table elles n'existaient qu'en mémoire et
                // étaient perdues à chaque fermeture ou arrêt de l'app (plusieurs heures de travail perdues deux fois). Retrouvées au scan
                // suivant si le fichier n'a pas changé (taille + date de modification) ; supprimées une fois le fichier enregistré.
                // Verdicts « Non identifié / Audio illisible / Fichier coupé… » d'une session précédente (2026-10-14) : sans eux,
                // chaque redémarrage relançait tous ces fichiers et en remplissait le journal (248 alertes sur 259 un matin
                // étaient des fichiers déjà jugés la veille). Valables tant que le fichier ne change pas, 30 jours au plus.
                st.execute("""
                    CREATE TABLE IF NOT EXISTS skipped_verdicts (
                        path    TEXT    PRIMARY KEY,
                        size    INTEGER NOT NULL,
                        mtime   INTEGER NOT NULL,
                        reason  TEXT    NOT NULL,
                        message TEXT    NOT NULL,
                        ts      INTEGER NOT NULL
                    )""");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS pending_identified (
                        path  TEXT    PRIMARY KEY,
                        size  INTEGER NOT NULL,
                        mtime INTEGER NOT NULL,
                        json  TEXT    NOT NULL,
                        ts    INTEGER NOT NULL
                    )""");
                // Date de chaque identification en attente, lue au démarrage sans charger les tags (« ts » est rangé après le
                // json : sans cet index couvrant, SQLite lirait les ~200 Mo de tags pour 18 000 lignes).
                st.execute("CREATE INDEX IF NOT EXISTS idx_pending_stamp ON pending_identified(path, size, mtime, ts)");
                st.execute("""
                    CREATE TABLE IF NOT EXISTS image_cache (
                        key   TEXT    PRIMARY KEY,
                        ext   TEXT    NOT NULL,
                        bytes BLOB    NOT NULL,
                        ts    INTEGER NOT NULL
                    )""");
            }
        } catch (Exception e) {
            LOG.warning("Cache SQLite indisponible : " + e.getMessage());
            conn = null;
        }
    }

    // ── Recording Search ─────────────────────────────────────────────────────

    public synchronized String getRecordingSearch(String queryHash) {
        if (conn == null) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT json FROM recordings WHERE query_hash=? AND ts>?")) {
            ps.setString(1, queryHash);
            ps.setLong(2, System.currentTimeMillis() - ttlMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) { return null; }
    }

    public synchronized void putRecordingSearch(String queryHash, String json) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO recordings(query_hash,json,ts) VALUES(?,?,?)")) {
            ps.setString(1, queryHash);
            ps.setString(2, json);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) { LOG.fine("putRecordingSearch : " + e.getMessage()); }
    }

    // ── Recording Lookup (par MBID) ──────────────────────────────────────────

    public synchronized String getLookup(String mbid) {
        if (conn == null) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT json FROM lookups WHERE mbid=? AND ts>?")) {
            ps.setString(1, mbid);
            ps.setLong(2, System.currentTimeMillis() - ttlMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) { return null; }
    }

    public synchronized void putLookup(String mbid, String json) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO lookups(mbid,json,ts) VALUES(?,?,?)")) {
            ps.setString(1, mbid);
            ps.setString(2, json);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) { LOG.fine("putLookup : " + e.getMessage()); }
    }

    // ── Cache image binaire (pochettes CAA/FanArt/podcasts) ──────────────────

    public record CachedImage(byte[] bytes, String ext) {}

    public synchronized CachedImage getCachedImage(String key) {
        if (conn == null) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT bytes,ext FROM image_cache WHERE key=? AND ts>?")) {
            ps.setString(1, key);
            ps.setLong(2, System.currentTimeMillis() - ttlMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new CachedImage(rs.getBytes(1), rs.getString(2)) : null;
            }
        } catch (Exception e) { return null; }
    }

    public synchronized void putCachedImage(String key, byte[] bytes, String ext) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO image_cache(key,ext,bytes,ts) VALUES(?,?,?,?)")) {
            ps.setString(1, key);
            ps.setString(2, ext);
            ps.setBytes(3, bytes);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) { LOG.fine("putCachedImage : " + e.getMessage()); }
    }

    // ── Historique des corrections ────────────────────────────────────────────

    public synchronized void recordCorrection(String filePath, String field, String oldVal, String newVal) {
        if (conn == null) return;
        if (newVal == null || newVal.equals(oldVal)) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO corrections(path,field,old_value,new_value,ts) VALUES(?,?,?,?,?)")) {
            ps.setString(1, filePath);
            ps.setString(2, field);
            ps.setString(3, oldVal);
            ps.setString(4, newVal);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) { LOG.warning("recordCorrection : " + e.getMessage()); }
    }

    // ── Undo persistant ────────────────────────────────────────────────────────

    /** Snapshot avant/après une édition manuelle — voir UndoManager, rejoué au démarrage. */
    public record UndoRow(String path, String description, String beforeJson, String afterJson, long ts) {}

    /** Best-effort : un échec d'écriture ici ne doit jamais empêcher l'undo en mémoire de
     *  fonctionner pour la session en cours (voir UndoManager.push). */
    public synchronized void pushUndoHistory(String path, String description, String beforeJson,
                                              String afterJson, int maxHistory) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO undo_history(path,description,before_json,after_json,ts) VALUES(?,?,?,?,?)")) {
            ps.setString(1, path);
            ps.setString(2, description);
            ps.setString(3, beforeJson);
            ps.setString(4, afterJson);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) { LOG.warning("pushUndoHistory : " + e.getMessage()); return; }
        // Purge au-delà de maxHistory — log borné, pas un historique permanent façon
        // tagging_history (voir commentaire de classe UndoManager).
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM undo_history WHERE id NOT IN "
                    + "(SELECT id FROM undo_history ORDER BY ts DESC LIMIT " + maxHistory + ")");
        } catch (Exception e) { LOG.warning("pushUndoHistory (purge) : " + e.getMessage()); }
    }

    /** Ordonné du plus ancien au plus récent — à rejouer tel quel via UndoManager.push() pour que
     *  la commande la plus récente se retrouve en haut de la pile undo reconstituée. */
    public synchronized List<UndoRow> loadUndoHistory(int limit) {
        List<UndoRow> out = new ArrayList<>();
        if (conn == null) return out;
        String sql = "SELECT path,description,before_json,after_json,ts FROM undo_history "
                + "ORDER BY ts DESC LIMIT " + limit;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(new UndoRow(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getLong(5)));
            }
        } catch (Exception e) { LOG.warning("loadUndoHistory : " + e.getMessage()); return out; }
        Collections.reverse(out);
        return out;
    }

    // ── Historique personnel (tagging_history + file_history) ────────────────

    /**
     * Génère une clé cache synthétique pour les fichiers identifiés sans MBID réel
     * (ex: résultat SongRec seul). Préfixe "syn_" pour les distinguer des MBIDs MB.
     */
    public static String syntheticKey(String artist, String title) {
        String s = (artist + "###" + title).toLowerCase().trim();
        return "syn_" + Integer.toHexString(s.hashCode() & 0x7FFFFFFF);
    }

    /**
     * Sauvegarde le TagInfo final dans l'historique personnel.
     * Accepte un keyOverride pour les fichiers sans recordingMbid (SongRec, AudD…).
     */
    public synchronized void saveTaggingHistory(TagInfo t) {
        saveTaggingHistory(t, t.recordingMbid);
    }

    public synchronized void saveTaggingHistory(TagInfo t, String key) {
        if (conn == null || key == null || key.isBlank()) return;
        String json;
        try {
            json = mapper.writeValueAsString(t);
        } catch (Exception e) { LOG.warning("saveTaggingHistory (sérialisation) : " + e.getMessage()); return; }
        writeWithRetry("saveTaggingHistory", key, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO tagging_history(mbid,artist,title,album,year,json,ts) VALUES(?,?,?,?,?,?,?)")) {
                ps.setString(1, key);
                ps.setString(2, t.artist);
                ps.setString(3, t.title);
                ps.setString(4, t.album);
                ps.setString(5, t.year);
                ps.setString(6, json);
                ps.setLong(7, System.currentTimeMillis());
                ps.executeUpdate();
            }
        });
    }

    /**
     * Récupère le TagInfo de l'historique pour un MBID donné.
     * Retourne null si non trouvé.
     */
    public synchronized TagInfo getTaggingHistory(String mbid) {
        if (conn == null || mbid == null || mbid.isBlank()) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT json FROM tagging_history WHERE mbid=?")) {
            ps.setString(1, mbid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapper.readValue(rs.getString(1), TagInfo.class);
            }
        } catch (Exception e) { LOG.fine("getTaggingHistory : " + e.getMessage()); }
        return null;
    }

    /**
     * Source d'identification — détermine le niveau de confiance dans le cache :
     *  "songrec"  : empreinte Shazam  → confiance totale (audio content)
     *  "acoustid" : empreinte AcoustID → confiance totale (audio content)
     *  "mbid"     : MBID existant dans le fichier → confiance totale
     *  "text"     : recherche MB par texte seulement → faible confiance (tags peuvent être faux)
     */
    public static final String SOURCE_SONGREC  = "songrec";
    public static final String SOURCE_ACOUSTID = "acoustid";
    public static final String SOURCE_MBID     = "mbid";
    public static final String SOURCE_TEXT     = "text";
    /** Fichier marqué "déjà taggué" manuellement (MainFrame.markAsAlreadyTagged()) — pas identifié
     *  par OpenTagger lui-même, juste tamponné à partir de ses tags déjà présents sur le disque. */
    public static final String SOURCE_EXISTING = "existing";
    // Distinct de SOURCE_EXISTING (qui signifie "confirmé manuellement par l'utilisateur", voir
    // MainFrame.java) — celui-ci signifie "aucune méthode n'a rien confirmé, tags existants
    // utilisés en dernier recours tels quels" (voir TaggingWorker.findTags(), 2026-08-16).
    public static final String SOURCE_UNVERIFIED_TAGS = "unverified_tags";
    /** Album entier identifié par checksum de durées de pistes (TOC CDDA approximé), pas par
     *  empreinte audio piste par piste — voir TaggingWorker.findTags() étape 0.6 et
     *  MusicBrainzClient.lookupByToc(). Confiance élevée (le checksum porte sur TOUT l'album, pas
     *  une seule piste) mais distincte de SOURCE_ACOUSTID/SOURCE_SONGREC (jamais d'analyse du
     *  contenu audio réel, uniquement les durées déclarées par les fichiers). */
    public static final String SOURCE_DISCID   = "discid";
    /** URL Bandcamp devinée depuis artiste+titre (jamais recherchée — bandcamp.com/search est
     *  bloqué, voir BandcampClient) puis VÉRIFIÉE par similarité avant application — voir
     *  TaggingWorker.findTags() étape 6a. Distincte de SOURCE_UNVERIFIED_TAGS (repli sans aucune
     *  vérification externe, juste en dessous dans la cascade) : celle-ci a été confirmée par le
     *  contenu réel d'une page Bandcamp, pas seulement les tags locaux du fichier. */
    public static final String SOURCE_BANDCAMP = "bandcamp";
    /** Piste rattachée à une release déjà "épinglée" par une autre piste du même groupe/album dans
     *  ce même lot de taguage (matching par numéro de piste ou similarité de titre contre la
     *  tracklist complète de la release) — voir TaggingWorker.groupPinnedRelease et findTags()
     *  étape 0.65. Distincte de SOURCE_DISCID (checksum de durées sur TOUT le dossier) : ici,
     *  seule UNE piste du groupe a été vérifiée (audio ou texte à haute confiance), les autres
     *  suivent sans vérification individuelle propre — évite juste que des pistes du même album
     *  divergent vers des éditions MusicBrainz différentes. */
    public static final String SOURCE_GROUP_PIN = "group_pin";
    /** Fichier rattaché à la parution MusicBrainz qui explique TOUT son dossier d'album (titres et durées de chaque
     *  fichier, nom de l'album, artiste) — voir AlbumFirst et TaggingWorker.findTags() étape 0.63 (2026-11-07). Prouve
     *  l'ALBUM comme le TOC, par les titres en plus des durées. */
    public static final String SOURCE_ALBUM = "album";
    /** Même chose d'après une parution Discogs (2e source quand MusicBrainz ne connaît pas l'album, voir AlbumFirst). */
    public static final String SOURCE_ALBUM_DISCOGS = "album-discogs";

    /** Identification par album entier, d'après MusicBrainz ou Discogs ? */
    public static boolean isAlbumSource(String source) {
        return SOURCE_ALBUM.equals(source) || SOURCE_ALBUM_DISCOGS.equals(source);
    }
    // "beets" et "headphones" peuvent encore apparaître dans file_history (identifications
    // antérieures au 2026-09-25) : ces deux bases tierces ont été retirées de l'identification, ces
    // lignes sont traitées comme toute source non vérifiée par l'audio (étape 0 : SongRec re-vérifie).

    /** Enregistre l'association chemin de fichier → MBID après un taguage. */
    public synchronized void recordFileTagging(String path, String mbid) {
        recordFileTagging(path, mbid, SOURCE_TEXT);
    }

    /** Enregistre l'association chemin de fichier → MBID avec la source d'identification. */
    public synchronized void recordFileTagging(String path, String mbid, String source) {
        if (conn == null || path == null) return;
        writeWithRetry("recordFileTagging", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO file_history(path,mbid,ts,identified_by) VALUES(?,?,?,?)")) {
                ps.setString(1, path);
                ps.setString(2, mbid != null ? mbid : "");
                ps.setLong(3, System.currentTimeMillis());
                ps.setString(4, source != null ? source : SOURCE_TEXT);
                ps.executeUpdate();
            }
        });
    }

    /** Supprime l'entrée d'un chemin de fichier dans file_history (après renommage). */
    public synchronized void deleteFileHistory(String path) {
        if (conn == null || path == null) return;
        writeWithRetry("deleteFileHistory", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM file_history WHERE path=?")) {
                ps.setString(1, path);
                ps.executeUpdate();
            }
        });
    }

    @FunctionalInterface
    private interface SqlAction { void run() throws Exception; }

    private static final int  WRITE_RETRY_ATTEMPTS  = 3;
    private static final long WRITE_RETRY_DELAY_MS  = 500;

    /**
     * Exécute une écriture SQLite avec ré-essais sur SQLITE_BUSY — busy_timeout (20s, voir init())
     * absorbe déjà la contention normale d'UNE connexion, mais chaque instance de MetadataCache
     * (une par tâche/fichier, voir TaggingWorker.processEntry()) ouvre sa PROPRE connexion : sous
     * batch.threads=12+ écritures simultanées (plus InfoCompleterWorker en parallèle, conflit
     * volontairement autorisé avec TAGGING — voir WorkerHub.conflictsWith()), même 20s peut ne pas
     * suffire lors d'une rafale. Avant ce correctif, cet échec était DÉFINITIF (juste un
     * avertissement) — cause racine confirmée en direct (2026-08-29) d'une explosion de doublons :
     * recordFileTagging échoue silencieusement → l'historique "déjà tagué" n'est jamais écrit → le
     * fichier redevient "non traité" au scan suivant → ré-identifié → re-déplacé vers une
     * destination déjà occupée → FileRenamer incrémente un suffixe "(N)" au lieu de reconnaître un
     * doublon (jusqu'à 99 copies observées du même morceau). 3 tentatives, backoff court (0,5s/1s/
     * 1,5s) : gère la rafale sans transformer un échec définitif en attente interminable.
     */
    private static boolean writeWithRetry(String opName, String path, SqlAction action) {
        for (int attempt = 1; attempt <= WRITE_RETRY_ATTEMPTS; attempt++) {
            try {
                action.run();
                return true;
            } catch (Exception e) {
                boolean busy = e instanceof org.sqlite.SQLiteException se
                        && se.getResultCode() == org.sqlite.SQLiteErrorCode.SQLITE_BUSY;
                if (!busy || attempt == WRITE_RETRY_ATTEMPTS) {
                    LOG.warning(opName + " (" + path + ") : " + e.getMessage()
                            + (attempt > 1 ? " [après " + attempt + " tentative(s)]" : ""));
                    return false;
                }
                try { Thread.sleep(WRITE_RETRY_DELAY_MS * attempt); } catch (InterruptedException ignored) {}
            }
        }
        return false;
    }

    /**
     * Retourne le MBID précédemment appliqué à ce chemin, ou null.
     * Permet de re-tagger instantanément depuis l'historique sans appel réseau.
     */
    public synchronized String getFileTagging(String path) {
        if (conn == null || path == null) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT mbid FROM file_history WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String m = rs.getString(1);
                    return (m != null && !m.isBlank()) ? m : null;
                }
            }
        } catch (Exception e) { /* silencieux */ }
        return null;
    }

    /**
     * Retourne la source d'identification pour un chemin donné.
     * "songrec" / "acoustid" / "mbid" → confiance totale
     * "text" / null → faible confiance, SongRec doit re-vérifier
     */
    /** Ce qu'OpenTagger sait de l'enregistrement d'un fichier : la source de son identification et la date. */
    public record HistoryRow(String source, long ts) {}

    /** {@code null} si OpenTagger n'a jamais enregistré ce fichier (contrairement à getFileTaggingSource, qui dit « text »). */
    public synchronized HistoryRow fileHistoryRow(String path) {
        if (conn == null || path == null) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT identified_by, ts FROM file_history WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new HistoryRow(rs.getString(1) == null ? "" : rs.getString(1), rs.getLong(2));
            }
        } catch (Exception e) { /* silencieux, comme getFileTaggingSource */ }
        return null;
    }

    public synchronized String getFileTaggingSource(String path) {
        if (conn == null || path == null) return SOURCE_TEXT;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT identified_by FROM file_history WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String s = rs.getString(1);
                    return (s != null && !s.isBlank()) ? s : SOURCE_TEXT;
                }
            }
        } catch (Exception e) { /* silencieux */ }
        return SOURCE_TEXT;
    }

    /**
     * Charge uniquement les chemins des fichiers déjà tagués (Set<path>).
     * Version légère pour le scan initial : évite de charger les TagInfo en RAM.
     */
    public synchronized java.util.Set<String> loadTaggedPaths() {
        // Casse ignorée sous Windows : la bibliothèque contient des dossiers qui ne diffèrent que par la casse, et sans cela un fichier
        // déjà tagué était retrouvé « inconnu » dès que son chemin était écrit autrement que dans l'historique.
        java.util.Set<String> set = PathIdentity.newPathSet();
        if (conn == null) return set;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT path FROM file_history WHERE mbid IS NOT NULL AND mbid != ''")) {
            while (rs.next()) set.add(rs.getString(1));
        } catch (Exception e) { LOG.warning("loadTaggedPaths: " + e.getMessage()); }
        return set;
    }

    /**
     * Charge toute la table file_history en mémoire (path → mbid).
     * Remplace les N appels unitaires à getFileTagging() pendant le scan initial.
     */
    public synchronized java.util.Map<String, String> loadFileHistoryMap() {
        java.util.Map<String, String> map = PathIdentity.newPathMap();
        if (conn == null) return map;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT path, mbid FROM file_history WHERE mbid IS NOT NULL AND mbid != ''")) {
            while (rs.next()) map.put(rs.getString(1), rs.getString(2));
        } catch (Exception e) { LOG.warning("loadFileHistoryMap: " + e.getMessage()); }
        return map;
    }

    /**
     * Charge toute la table tagging_history en mémoire (mbid → TagInfo).
     * Remplace les N appels unitaires à getTaggingHistory() pendant le scan initial.
     */
    public synchronized java.util.Map<String, TagInfo> loadTaggingHistoryMap() {
        java.util.Map<String, TagInfo> map = new java.util.HashMap<>();
        if (conn == null) return map;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT mbid, json FROM tagging_history")) {
            while (rs.next()) {
                try {
                    TagInfo ti = mapper.readValue(rs.getString(2), TagInfo.class);
                    map.put(rs.getString(1), ti);
                } catch (Exception ignored) {}
            }
        } catch (Exception e) { LOG.warning("loadTaggingHistoryMap: " + e.getMessage()); }
        return map;
    }

    /** Nombre total d'entrées dans l'historique personnel. */
    public synchronized int historyCount() {
        if (conn == null) return 0;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM tagging_history")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception e) { return 0; }
    }

    /**
     * Recherche dans l'historique — filtre optionnel sur artiste et/ou titre.
     * Retourne au plus 5000 entrées, triées par date décroissante.
     */
    public List<HistoryEntry> queryHistory(String artistFilter, String titleFilter) {
        List<HistoryEntry> list = new ArrayList<>();
        if (conn == null) return list;
        String af = artistFilter != null ? artistFilter.toLowerCase().trim() : "";
        String tf = titleFilter  != null ? titleFilter .toLowerCase().trim() : "";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT mbid,artist,title,album,year,ts FROM tagging_history ORDER BY ts DESC LIMIT 5000")) {
            while (rs.next()) {
                String art = nullStr(rs.getString("artist"));
                String tit = nullStr(rs.getString("title"));
                if (!af.isBlank() && !art.toLowerCase().contains(af)) continue;
                if (!tf.isBlank() && !tit.toLowerCase().contains(tf))  continue;
                list.add(new HistoryEntry(
                    nullStr(rs.getString("mbid")),
                    art, tit,
                    nullStr(rs.getString("album")),
                    nullStr(rs.getString("year")),
                    rs.getLong("ts")));
            }
        } catch (Exception e) { LOG.warning("queryHistory : " + e.getMessage()); }
        return list;
    }

    public record HistoryEntry(
        String mbid, String artist, String title, String album, String year, long ts) {}

    /**
     * Historique des corrections manuelles — écrit par MainFrame.recordFieldCorrections()
     * (voir applyDetail()), lu ici. Jusqu'à ce correctif, la table `corrections` était créée et
     * écrivable mais sans aucun appelant ni lecteur dans tout le dépôt : voir HistoryDialog,
     * onglet "Corrections".
     */
    public List<CorrectionEntry> queryCorrections(int limit) {
        List<CorrectionEntry> list = new ArrayList<>();
        if (conn == null) return list;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT path,field,old_value,new_value,ts FROM corrections ORDER BY ts DESC LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next())
                    list.add(new CorrectionEntry(
                        nullStr(rs.getString("path")),
                        nullStr(rs.getString("field")),
                        nullStr(rs.getString("old_value")),
                        nullStr(rs.getString("new_value")),
                        rs.getLong("ts")));
            }
        } catch (Exception e) { LOG.warning("queryCorrections : " + e.getMessage()); }
        return list;
    }

    public record CorrectionEntry(
        String path, String field, String oldValue, String newValue, long ts) {}

    public record ExportEntry(
        String mbid, String artist, String title, String album, String year, String json, long ts) {}

    /**
     * Exporte tout l'historique personnel au format ExportEntry (inclut le JSON complet).
     * Utilisé pour partager la base avec d'autres utilisateurs.
     */
    public List<ExportEntry> exportHistory() {
        List<ExportEntry> list = new ArrayList<>();
        if (conn == null) return list;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT mbid,artist,title,album,year,json,ts FROM tagging_history ORDER BY ts DESC")) {
            while (rs.next()) list.add(new ExportEntry(
                nullStr(rs.getString("mbid")),
                nullStr(rs.getString("artist")),
                nullStr(rs.getString("title")),
                nullStr(rs.getString("album")),
                nullStr(rs.getString("year")),
                nullStr(rs.getString("json")),
                rs.getLong("ts")));
        } catch (Exception e) { LOG.warning("exportHistory : " + e.getMessage()); }
        return list;
    }

    /**
     * Importe des entrées dans l'historique (INSERT OR IGNORE — ne remplace pas les entrées existantes).
     * Retourne le nombre d'entrées réellement insérées.
     */
    public int importHistory(List<ExportEntry> entries) {
        if (conn == null || entries.isEmpty()) return 0;
        int count = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO tagging_history(mbid,artist,title,album,year,json,ts) VALUES(?,?,?,?,?,?,?)")) {
            for (ExportEntry e : entries) {
                if (e.mbid().isBlank()) continue;
                ps.setString(1, e.mbid());
                ps.setString(2, e.artist());
                ps.setString(3, e.title());
                ps.setString(4, e.album());
                ps.setString(5, e.year());
                ps.setString(6, e.json());
                ps.setLong(7, e.ts());
                if (ps.executeUpdate() > 0) count++;
            }
        } catch (Exception e) { LOG.warning("importHistory : " + e.getMessage()); }
        return count;
    }

    // ── Cache du scan (path → TagInfo déjà lu, valide tant que mtime/size collent) ───

    public record ScanCacheEntry(long mtime, long size, TagInfo tagInfo) {}

    /**
     * Charge tout scan_cache en mémoire en un seul aller-retour (path → mtime/size/TagInfo),
     * pour éviter N requêtes SQL individuelles pendant le scan d'une bibliothèque de 100k+
     * fichiers — même principe que loadFileHistoryMap()/loadTaggingHistoryMap().
     * {@code null} si la lecture a échoué (connexion fermée en cours de route…) : une table vide ou partielle ne doit pas
     * passer pour le cache.
     */
    public synchronized java.util.Map<String, ScanCacheEntry> loadScanCacheMap() {
        java.util.Map<String, ScanCacheEntry> map = PathIdentity.newPathMap();
        if (conn == null) return map;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT path, mtime, size, json FROM scan_cache")) {
            while (rs.next()) {
                try {
                    TagInfo ti = TagReader.dropPlaceholders(mapper.readValue(rs.getString(4), TagInfo.class));
                    map.put(rs.getString(1), new ScanCacheEntry(rs.getLong(2), rs.getLong(3), ti));
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            LOG.warning("loadScanCacheMap: " + e.getMessage());
            return null;
        }
        return map;
    }

    /** Enregistre (ou met à jour) le TagInfo lu pour ce chemin, avec son empreinte mtime/size. */
    // ── Identifications en attente d'enregistrement (survivent à une fermeture) ──────────────────────────────────────────────

    /** Mémorise une identification pas encore enregistrée, avec l'empreinte (taille, date) du fichier au moment où elle a été faite. */
    public synchronized void savePendingIdentified(String path, long size, long mtime, TagInfo ti) {
        if (conn == null || path == null || ti == null) return;
        String json;
        try { json = mapper.writeValueAsString(ti); }
        catch (Exception e) { LOG.fine("savePendingIdentified (sérialisation): " + e.getMessage()); return; }
        writeWithRetry("savePendingIdentified", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO pending_identified(path,size,mtime,json,ts) VALUES(?,?,?,?,?)")) {
                ps.setString(1, path);
                ps.setLong(2, size);
                ps.setLong(3, mtime);
                ps.setString(4, json);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
            }
        });
    }

    /** L'identification mémorisée pour ce fichier, SEULEMENT si le fichier est inchangé (même taille, même date) ; sinon {@code null}. */
    /** Taille, date de modification du fichier et date de la décision (identification en attente, verdict « Ignoré »). */
    public record DecisionStamp(long size, long mtime, long ts) {}

    /** Toutes les identifications en attente d'enregistrement, sans leurs tags (voir idx_pending_stamp). */
    public synchronized Map<String, DecisionStamp> pendingStamps() {
        return stamps("SELECT path, size, mtime, ts FROM pending_identified INDEXED BY idx_pending_stamp");
    }

    /** Tous les verdicts « Ignoré » retenus. */
    public synchronized Map<String, DecisionStamp> verdictStamps() {
        return stamps("SELECT path, size, mtime, ts FROM skipped_verdicts");
    }

    /** Chemins identifiés ET enregistrés par OpenTagger depuis {@code since} (historique écrit à l'enregistrement). null si la
     *  base est illisible : on ne sait pas, et dans le doute rien n'est remis en attente. */
    public synchronized java.util.Set<String> identifiedSince(long since) {
        if (conn == null) return null;
        java.util.Set<String> set = PathIdentity.newPathSet();
        try (PreparedStatement ps = conn.prepareStatement("SELECT path FROM file_history WHERE ts >= ?")) {
            ps.setLong(1, since);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) set.add(rs.getString(1));
            }
        } catch (Exception e) {
            LOG.warning("identifiedSince: " + e.getMessage());
            return null;
        }
        return set;
    }

    private Map<String, DecisionStamp> stamps(String sql) {
        Map<String, DecisionStamp> out = new java.util.HashMap<>();
        if (conn == null) return out;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.put(rs.getString(1), new DecisionStamp(rs.getLong(2), rs.getLong(3), rs.getLong(4)));
        } catch (Exception e) { LOG.fine("stamps: " + e.getMessage()); }
        return out;
    }

    public synchronized TagInfo loadPendingIdentified(String path, long size, long mtime) {
        if (conn == null || path == null) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT size, mtime, json FROM pending_identified WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                if (rs.getLong(1) != size || rs.getLong(2) != mtime) return null; // le fichier a changé depuis : on ne s'y fie plus
                return mapper.readValue(rs.getString(3), TagInfo.class);
            }
        } catch (Exception e) { LOG.fine("loadPendingIdentified: " + e.getMessage()); return null; }
    }

    // ── Verdicts « Ignoré » retenus d'une session à l'autre ────────────────────────────────────────────────────────────

    /** Un verdict retenu : motif (nom de SkipReason, vide si inconnu), message montré, date (ms). */
    public record SkippedVerdict(String reason, String message, long ts) {}

    /** Au-delà, le fichier est retenté (MusicBrainz, AcoustID et Shazam apprennent de nouveaux morceaux). */
    public static final long SKIPPED_VERDICT_DAYS = 30;

    public synchronized void saveSkippedVerdict(String path, long size, long mtime, String reason, String message) {
        if (conn == null || path == null) return;
        writeWithRetry("saveSkippedVerdict", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO skipped_verdicts(path,size,mtime,reason,message,ts) VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, path);
                ps.setLong(2, size);
                ps.setLong(3, mtime);
                ps.setString(4, reason == null ? "" : reason);
                ps.setString(5, message == null ? "" : message);
                ps.setLong(6, System.currentTimeMillis());
                ps.executeUpdate();
            }
        });
    }

    /** Le verdict retenu pour ce fichier, SEULEMENT s'il est inchangé et que le verdict a moins de 30 jours ; sinon null. */
    public synchronized SkippedVerdict loadSkippedVerdict(String path, long size, long mtime) {
        if (conn == null || path == null) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT size, mtime, reason, message, ts FROM skipped_verdicts WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getLong(1) != size || rs.getLong(2) != mtime) return null;
                long ts = rs.getLong(5);
                if (System.currentTimeMillis() - ts > SKIPPED_VERDICT_DAYS * 24 * 3600_000L) return null;
                return new SkippedVerdict(rs.getString(3), rs.getString(4), ts);
            }
        } catch (Exception e) { LOG.fine("loadSkippedVerdict: " + e.getMessage()); return null; }
    }

    /** Remplace le JSON d'une identification en attente SEULEMENT s'il n'a pas changé depuis sa lecture (ni enregistrée ni
     *  refaite entre-temps) — voir CaseRepairWorker. Vrai si la ligne a été mise à jour. */
    public synchronized boolean updatePendingJsonIfUnchanged(String path, String oldJson, String newJson) {
        if (conn == null || path == null) return false;
        boolean[] done = { false };
        writeWithRetry("updatePendingJsonIfUnchanged", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE pending_identified SET json=? WHERE path=? AND json=?")) {
                ps.setString(1, newJson);
                ps.setString(2, path);
                ps.setString(3, oldJson);
                done[0] = ps.executeUpdate() == 1;
            }
        });
        return done[0];
    }

    /** Le JSON brut de l'identification en attente de ce fichier, ou {@code null}. */
    public synchronized String pendingJson(String path) {
        if (conn == null || path == null) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT json FROM pending_identified WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        } catch (Exception e) { LOG.fine("pendingJson: " + e.getMessage()); return null; }
    }

    /** Chemin de la base, pour une lecture en masse sur une connexion à part (WAL : n'attend pas les écritures). */
    public static String dbPath() { return DB_PATH; }

    /** Oublie l'identification en attente de ce fichier (appelé quand il vient d'être enregistré). */
    public synchronized void deletePendingIdentified(String path) {
        if (conn == null || path == null) return;
        writeWithRetry("deletePendingIdentified", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM pending_identified WHERE path=?")) {
                ps.setString(1, path);
                ps.executeUpdate();
            }
        });
    }

    /** Une ligne de scan_cache avec son chemin. */
    public record ScanCacheRow(String path, long mtime, long size, TagInfo tagInfo) {}

    /**
     * Lignes de scan_cache des fichiers placés DIRECTEMENT dans {@code dir} (pas dans ses sous-dossiers) — lecture par plage
     * de la clé primaire, sans parcourir toute la table. Les lignes peuvent être périmées (fichier déplacé, ou réécrit depuis
     * le dernier scan) : l'appelant compare mtime au fichier réel.
     */
    public synchronized List<ScanCacheRow> scanCacheInDir(String dir) {
        List<ScanCacheRow> out = new java.util.ArrayList<>();
        if (conn == null || dir == null || dir.isBlank()) return out;
        String prefix = dir.endsWith(java.io.File.separator) ? dir : dir + java.io.File.separator;
        String upper = prefix.substring(0, prefix.length() - 1) + (char) (prefix.charAt(prefix.length() - 1) + 1);
        try (PreparedStatement ps = conn.prepareStatement("SELECT path, mtime, size, json FROM scan_cache WHERE path >= ? AND path < ?")) {
            ps.setString(1, prefix);
            ps.setString(2, upper);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String path = rs.getString(1);
                    if (path.indexOf(java.io.File.separatorChar, prefix.length()) >= 0) continue;   // sous-dossier
                    try {
                        TagInfo ti = TagReader.dropPlaceholders(mapper.readValue(rs.getString(4), TagInfo.class));
                        out.add(new ScanCacheRow(path, rs.getLong(2), rs.getLong(3), ti));
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            LOG.fine("scanCacheInDir: " + e.getMessage());
        }
        return out;
    }

    public synchronized void putScanCache(String path, long mtime, long size, TagInfo ti) {
        if (conn == null || path == null) return;
        String json;
        try {
            json = mapper.writeValueAsString(ti);
        } catch (Exception e) { LOG.fine("putScanCache (sérialisation): " + e.getMessage()); return; }
        writeWithRetry("putScanCache", path, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO scan_cache(path,mtime,size,json,ts) VALUES(?,?,?,?,?)")) {
                ps.setString(1, path);
                ps.setLong(2, mtime);
                ps.setLong(3, size);
                ps.setString(4, json);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
            }
        });
    }

    private static String nullStr(String s) { return s != null ? s : ""; }

    // ── Utilitaires ──────────────────────────────────────────────────────────

    /**
     * Génère une clé de cache stable pour une requête artist+title.
     * Le séparateur précédent était un octet NUL brut incrusté directement dans le
     * fichier source (fragile, invisible, non standard) ; remplacé par un échappement Unicode
     * propre qui ne peut pas non plus apparaître dans un tag réel. SHA-256 (au lieu d'un
     * hashCode 32 bits) élimine aussi le risque réel de collision sur une grande bibliothèque
     * (paradoxe des anniversaires ~54k requêtes distinctes).
     */
    public static String queryHash(String artist, String title) {
        try {
            String key = artist.trim().toLowerCase() + '\u0001' + title.trim().toLowerCase();
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 est toujours disponible dans un JRE standard
        }
    }

    // synchronized : appelé au début de chaque lot pendant qu'un scan lit loadTaggedPaths() sur la même connexion
    // — « loadTaggedPaths: stmt pointer is closed » vu en direct le 2026-10-11 (ensemble « déjà tagué » perdu).
    public synchronized void purgeExpired() {
        if (conn == null) return;
        long cutoff = System.currentTimeMillis() - ttlMs;
        try (PreparedStatement ps1 = conn.prepareStatement("DELETE FROM recordings WHERE ts<?");
             PreparedStatement ps2 = conn.prepareStatement("DELETE FROM lookups WHERE ts<?");
             PreparedStatement ps3 = conn.prepareStatement("DELETE FROM image_cache WHERE ts<?")) {
            ps1.setLong(1, cutoff); ps1.executeUpdate();
            ps2.setLong(1, cutoff); ps2.executeUpdate();
            ps3.setLong(1, cutoff); ps3.executeUpdate();
        } catch (Exception ignored) {}
    }

    /**
     * Supprime du scan_cache les entrées dont le fichier n'existe plus sur disque (déplacé/
     * supprimé/ancien point de montage retiré des dossiers surveillés) — jamais purgée jusqu'ici,
     * la table grossit indéfiniment : 622 406 lignes / 4,3 Go constatés en direct pour une
     * bibliothèque de ~96 000 fichiers. Combiné à un chargement dupliqué par scan concurrent
     * (voir MainFrame.acquireScanCacheMap()), c'est la cause directe d'un OutOfMemoryError observé
     * en direct au lancement (5 dossiers scannés en parallèle). Coûteux (un stat() par ligne, des
     * centaines de milliers d'appels) : à lancer en tâche de fond (SwingWorker), jamais sur l'EDT.
     */
    public int purgeStaleScanCache() {
        if (conn == null) return 0;
        List<String> stale = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT path FROM scan_cache")) {
            while (rs.next()) {
                String path = rs.getString(1);
                if (path == null || !Files.exists(Paths.get(path))) stale.add(path);
            }
        } catch (Exception e) { LOG.warning("purgeStaleScanCache (lecture) : " + e.getMessage()); return 0; }
        if (stale.isEmpty()) return 0;

        try {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM scan_cache WHERE path=?")) {
                for (String path : stale) { ps.setString(1, path); ps.addBatch(); }
                ps.executeBatch();
            }
            conn.commit();
        } catch (Exception e) {
            LOG.warning("purgeStaleScanCache (suppression) : " + e.getMessage());
            try { conn.rollback(); } catch (Exception ignored) {}
            return 0;
        } finally {
            try { conn.setAutoCommit(true); } catch (Exception ignored) {}
        }
        return stale.size();
    }

    /** Réclame l'espace disque libéré par les DELETE ci-dessus (SQLite ne rétrécit pas le fichier
     *  tout seul) — à lancer juste après purgeStaleScanCache()/purgeHistory(), hors EDT. */
    public void vacuum() {
        if (conn == null) return;
        try (Statement st = conn.createStatement()) { st.execute("VACUUM"); }
        catch (Exception e) { LOG.warning("vacuum : " + e.getMessage()); }
    }

    /** Tables purement techniques : recherches réseau, pochettes, lecture des tags au scan. Régénérées toutes seules, sans perte de travail. */
    public static final List<String> TECHNICAL_TABLES = List.of("lookups", "recordings", "image_cache", "scan_cache");
    /** Tables PERSONNELLES : ce qui a été tagué, les corrections manuelles, l'annulation. Non régénérables. */
    public static final List<String> PERSONAL_TABLES = List.of("tagging_history", "file_history", "corrections", "undo_history", "pending_identified",
            "skipped_verdicts");

    /** Nombre de lignes de chaque table concernée (pour montrer ce qui va partir avant de confirmer). */
    public synchronized java.util.Map<String, Long> countRows(boolean includePersonal) {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        if (conn == null) return out;
        for (String t : tablesToClear(includePersonal)) {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM \"" + t + "\"")) {
                out.put(t, rs.next() ? rs.getLong(1) : 0L);
            } catch (Exception e) { out.put(t, -1L); }
        }
        return out;
    }

    static List<String> tablesToClear(boolean includePersonal) {
        List<String> all = new ArrayList<>(TECHNICAL_TABLES);
        if (includePersonal) all.addAll(PERSONAL_TABLES);
        return all;
    }

    /**
     * Vide le cache d'un coup (puis récupère l'espace disque). {@code includePersonal=false} : cache technique seulement, l'historique
     * de taguage reste. {@code true} : TOUTE la base. Ne supprime jamais le fichier : le schéma reste, l'app continue de fonctionner.
     * À lancer hors EDT et sans aucun taguage/enregistrement en cours (VACUUM exige un accès exclusif).
     *
     * @return lignes supprimées par table
     */
    public synchronized java.util.Map<String, Integer> clearAll(boolean includePersonal) {
        if (conn == null) return java.util.Map.of();
        java.util.Map<String, Integer> removed = clearTables(conn, includePersonal);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        } catch (Exception e) { LOG.warning("clearAll (checkpoint) : " + e.getMessage()); }
        vacuum();
        return removed;
    }

    /** Cœur de {@link #clearAll}, sur une connexion donnée (testable sur une base en mémoire). Liste blanche de tables uniquement. */
    static java.util.Map<String, Integer> clearTables(Connection c, boolean includePersonal) {
        java.util.Map<String, Integer> removed = new java.util.LinkedHashMap<>();
        try {
            c.setAutoCommit(false);
            for (String t : tablesToClear(includePersonal)) {
                try (Statement st = c.createStatement()) {
                    removed.put(t, st.executeUpdate("DELETE FROM \"" + t + "\""));
                } catch (Exception e) { removed.put(t, -1); } // table absente : ignorée
            }
            c.commit();
        } catch (Exception e) {
            LOG.warning("clearTables : " + e.getMessage());
            try { c.rollback(); } catch (Exception ignored) {}
        } finally {
            try { c.setAutoCommit(true); } catch (Exception ignored) {}
        }
        return removed;
    }

    /** Supprime tout l'historique personnel (action irréversible, demande confirmation dans l'UI). */
    public void purgeHistory() {
        if (conn == null) return;
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM tagging_history");
            st.execute("DELETE FROM file_history");
            st.execute("DELETE FROM corrections");
        } catch (Exception ignored) {}
    }

    public void close() {
        try { if (conn != null && !conn.isClosed()) conn.close(); }
        catch (Exception ignored) {}
    }

    public boolean isAvailable() { return conn != null; }
}
