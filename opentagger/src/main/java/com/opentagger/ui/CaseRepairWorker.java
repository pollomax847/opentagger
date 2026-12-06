package com.opentagger.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.opentagger.CaseRepair;
import com.opentagger.Config;
import com.opentagger.DiskIoThrottle;
import com.opentagger.I18n;
import com.opentagger.MetadataCache;
import com.opentagger.MusicBrainzClient;
import com.opentagger.TagReader;
import com.opentagger.TagWriter;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Réparation, une seule fois, de la casse abîmée par l'ancienne capitalisation automatique (avant le 2026-12-05) : les
 * identifications en attente d'abord (avant qu'elles ne soient enregistrées), puis les fichiers déjà enregistrés. La
 * casse exacte vient de MusicBrainz (une requête par parution, au rythme de l'appli) ; seule la casse change, voir
 * {@link CaseRepair}.
 *
 * <p>Tout est noté dans {@code ~/.opentagger/reparation_casse/} : {@code journal.tsv} (avant → après, champ par champ),
 * {@code parutions_faites.txt} (reprise après une relance) et {@code termine.txt} une fois fini. Le journal suffit à
 * revenir en arrière (pas de copie d'annulation : des dizaines de milliers de fichiers pour quelques majuscules).
 */
final class CaseRepairWorker implements Runnable {

    static final Path DIR = Path.of(System.getProperty("user.home"), ".opentagger", "reparation_casse");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Une identification en attente ou un fichier enregistré à vérifier. */
    private record Item(String path, String release, String track, String recording, CaseRepair.Fields cur) {}

    /** {@code (chemin, champs corrigés)} : {@code pending} = vrai pour une identification en attente, faux pour un fichier. */
    private final BiConsumer<Map<String, CaseRepair.Fields>, Boolean> onRepaired;
    private volatile String status = I18n.t("Réparation de la casse · préparation");
    private int pendingFixed, filesFixed, filesFailed, releasesDone, releasesTotal, releasesLeft;

    CaseRepairWorker(BiConsumer<Map<String, CaseRepair.Fields>, Boolean> onRepaired) {
        this.onRepaired = onRepaired;
    }

    static boolean finished() { return Files.exists(DIR.resolve("termine.txt")); }

    /** Ligne pour la carte « En cours », {@code null} une fois terminé. */
    String statusLine() { return status; }

    @Override public void run() {
        try {
            Files.createDirectories(DIR);
            Set<String> done = new HashSet<>();
            Path donePath = DIR.resolve("parutions_faites.txt");
            if (Files.exists(donePath)) done.addAll(Files.readAllLines(donePath, StandardCharsets.UTF_8));

            Set<String> lower = csv(Config.get().capitalizeLowercaseWords(), true);
            Set<String> prefixes = csv(Config.get().capitalizeKeepPrefixes(), false);
            Map<String, List<Item>> pending = new LinkedHashMap<>(), saved = new LinkedHashMap<>();
            readCandidates(lower, prefixes, pending, saved, done);
            releasesTotal = pending.size() + saved.size();
            log("démarrage — %d parutions pour %d identifications en attente, %d parutions pour %d fichiers enregistrés",
                    pending.size(), count(pending), saved.size(), count(saved));

            MusicBrainzClient mb = new MusicBrainzClient();
            MetadataCache cache = new MetadataCache();
            TagWriter writer = new TagWriter();
            process(pending, "p:", donePath, mb, (items, rel) -> repairPending(items, rel, cache));
            process(saved, "f:", donePath, mb, (items, rel) -> repairFiles(items, rel, cache, writer));
            if (releasesLeft == 0) Files.writeString(DIR.resolve("termine.txt"), LocalDateTime.now() + "\n", StandardCharsets.UTF_8);
            log("%s — %d identifications en attente et %d fichiers corrigés, %d fichiers non réécrits%s",
                    releasesLeft == 0 ? "terminé" : "passe finie", pendingFixed, filesFixed, filesFailed,
                    releasesLeft == 0 ? "" : String.format(", %d parutions sans réponse reprises au prochain lancement", releasesLeft));
        } catch (Exception e) {
            log("arrêtée : %s (reprendra au prochain lancement)", e);
        } finally {
            status = null;
        }
    }

    private interface Repairer { void repair(List<Item> items, JsonNode release) throws Exception; }

    private void process(Map<String, List<Item>> groups, String tag, Path donePath, MusicBrainzClient mb, Repairer r)
            throws Exception {
        int failuresInARow = 0;
        long lastLog = System.currentTimeMillis();
        for (Map.Entry<String, List<Item>> g : groups.entrySet()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            String json;
            try {
                json = mb.lookupReleaseJson(g.getKey());
            } catch (Exception e) {
                json = null;
            }
            int http = json == null ? mb.lastHttpErrorStatus() : 0;
            if (http == 404 || http == 400) {
                // Parution supprimée ou fusionnée côté MusicBrainz : rien à comparer, on passe définitivement.
                Files.writeString(donePath, tag + g.getKey() + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                releasesDone++;
                continue;
            }
            if (json == null) {
                // MusicBrainz indisponible : on pause au lieu d'avancer sans rien faire (la parution sera reprise).
                if (++failuresInARow >= 10) {
                    log("MusicBrainz ne répond plus — pause de 10 min");
                    Thread.sleep(600_000);
                    failuresInARow = 0;
                }
                releasesLeft++;
                continue;
            }
            failuresInARow = 0;
            r.repair(g.getValue(), MAPPER.readTree(json));
            Files.writeString(donePath, tag + g.getKey() + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            releasesDone++;
            status = I18n.t("Réparation de la casse · %d / %d parutions", releasesDone, releasesTotal);
            if (System.currentTimeMillis() - lastLog > 600_000) {
                lastLog = System.currentTimeMillis();
                log("%d / %d parutions vérifiées — %d identifications en attente et %d fichiers corrigés",
                        releasesDone, releasesTotal, pendingFixed, filesFixed);
            }
            Thread.sleep(300);   // laisse la moitié du débit MusicBrainz au taguage
        }
    }

    private void repairPending(List<Item> items, JsonNode release, MetadataCache cache) throws IOException {
        Map<String, CaseRepair.Fields> fixed = new HashMap<>();
        for (Item it : items) {
            CaseRepair.Fields fix = CaseRepair.repair(release, it.track(), it.recording(), it.cur());
            if (fix == null) continue;
            String old = cache.pendingJson(it.path());
            if (old == null) continue;   // enregistrée entre-temps
            ObjectNode n = (ObjectNode) MAPPER.readTree(old);
            if (!same(n, it.cur())) continue;   // refaite entre-temps
            put(n, "title", fix.title()); put(n, "artist", fix.artist());
            put(n, "album", fix.album()); put(n, "albumArtist", fix.albumArtist());
            if (cache.updatePendingJsonIfUnchanged(it.path(), old, MAPPER.writeValueAsString(n))) {
                journal("attente", it.path(), it.cur(), fix);
                fixed.put(it.path(), fix);
                pendingFixed++;
            }
        }
        if (!fixed.isEmpty()) onRepaired.accept(fixed, true);
    }

    private void repairFiles(List<Item> items, JsonNode release, MetadataCache cache, TagWriter writer) {
        Map<String, CaseRepair.Fields> fixed = new HashMap<>();
        for (Item it : items) {
            if (CaseRepair.repair(release, it.track(), it.recording(), it.cur()) == null) continue;   // d'après le cache
            File f = new File(it.path());
            if (!f.isFile()) continue;
            java.util.concurrent.Semaphore gate = DiskIoThrottle.acquireFor(f);
            try {
                TagInfo now = TagReader.read(f);   // les étiquettes réelles, pas celles du cache
                CaseRepair.Fields cur = new CaseRepair.Fields(now.title, now.artist, now.album, now.albumArtist);
                CaseRepair.Fields fix = CaseRepair.repair(release, now.releaseTrackMbid, now.recordingMbid, cur);
                if (fix == null || !it.release().equals(now.releaseMbid)) continue;
                writer.writeCaseOnly(f, fix);
                if (fix.title() != null) now.title = fix.title();
                if (fix.artist() != null) now.artist = fix.artist();
                if (fix.album() != null) now.album = fix.album();
                if (fix.albumArtist() != null) now.albumArtist = fix.albumArtist();
                cache.putScanCache(f.getAbsolutePath(), f.lastModified(), f.length(), now);
                journal("fichier", it.path(), cur, fix);
                fixed.put(it.path(), fix);
                filesFixed++;
            } catch (Exception e) {
                filesFailed++;
                try { journalLine("échec", it.path(), "", String.valueOf(e.getMessage()), ""); } catch (IOException ignored) {}
            } finally {
                DiskIoThrottle.release(gate);
            }
        }
        if (!fixed.isEmpty()) onRepaired.accept(fixed, false);
    }

    // ── Lecture des candidats ────────────────────────────────────────────────────────────────────────────────────

    /** Lecture en une fois, sur une connexion à part en lecture seule (WAL : ne bloque ni n'attend l'appli). */
    private static void readCandidates(Set<String> lower, Set<String> prefixes, Map<String, List<Item>> pending,
                                       Map<String, List<Item>> saved, Set<String> done) throws Exception {
        String cols = "json_extract(json,'$.releaseMbid'), json_extract(json,'$.releaseTrackMbid'), "
                + "json_extract(json,'$.recordingMbid'), json_extract(json,'$.title'), json_extract(json,'$.artist'), "
                + "json_extract(json,'$.album'), json_extract(json,'$.albumArtist')";
        Set<String> pendingPaths = new HashSet<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:file:" + MetadataCache.dbPath() + "?mode=ro");
             Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=60000");
            try (ResultSet rs = st.executeQuery("SELECT path, " + cols + " FROM pending_identified")) {
                while (rs.next()) {
                    pendingPaths.add(rs.getString(1));
                    add(rs, lower, prefixes, pending, done, "p:");
                }
            }
            // Fichiers enregistrés par OpenTagger (date de taguage présente) avec une parution MusicBrainz.
            try (ResultSet rs = st.executeQuery("SELECT path, " + cols + " FROM scan_cache"
                    + " WHERE coalesce(json_extract(json,'$.releaseMbid'),'') <> ''"
                    + " AND coalesce(json_extract(json,'$.taggedDate'),'') <> ''")) {
                while (rs.next()) {
                    if (!pendingPaths.contains(rs.getString(1))) add(rs, lower, prefixes, saved, done, "f:");
                }
            }
        }
    }

    private static final java.util.regex.Pattern MBID =
            java.util.regex.Pattern.compile("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private static void add(ResultSet rs, Set<String> lower, Set<String> prefixes, Map<String, List<Item>> into,
                            Set<String> done, String tag) throws Exception {
        String rel = nz(rs.getString(2));
        // Seulement un identifiant MusicBrainz : vu le 2026-12-06, un ancien enregistrement du cache portait « 103127 »
        // (identifiant Discogs) — MB HTTP 400 à chaque passage, jamais marqué fait, redemandé à chaque démarrage.
        if (!MBID.matcher(rel).matches() || done.contains(tag + rel)) return;
        CaseRepair.Fields cur = new CaseRepair.Fields(nz(rs.getString(5)), nz(rs.getString(6)), nz(rs.getString(7)), nz(rs.getString(8)));
        // Seulement ce qui a pu sortir de l'ancienne capitalisation : les quatre champs doivent en avoir la forme.
        for (String v : new String[]{ cur.title(), cur.artist(), cur.album(), cur.albumArtist() })
            if (!CaseRepair.couldBeLegacyOutput(v, lower, prefixes)) return;
        into.computeIfAbsent(rel, k -> new ArrayList<>())
                .add(new Item(rs.getString(1), rel, nz(rs.getString(3)), nz(rs.getString(4)), cur));
    }

    // ── Outils ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static boolean same(ObjectNode n, CaseRepair.Fields f) {
        return n.path("title").asText("").equals(f.title()) && n.path("artist").asText("").equals(f.artist())
                && n.path("album").asText("").equals(f.album()) && n.path("albumArtist").asText("").equals(f.albumArtist());
    }

    private static void put(ObjectNode n, String k, String v) { if (v != null) n.put(k, v); }

    private void journal(String kind, String path, CaseRepair.Fields cur, CaseRepair.Fields fix) throws IOException {
        if (fix.title() != null) journalLine(kind, path, "titre", cur.title(), fix.title());
        if (fix.artist() != null) journalLine(kind, path, "artiste", cur.artist(), fix.artist());
        if (fix.album() != null) journalLine(kind, path, "album", cur.album(), fix.album());
        if (fix.albumArtist() != null) journalLine(kind, path, "artiste de l'album", cur.albumArtist(), fix.albumArtist());
    }

    private static synchronized void journalLine(String kind, String path, String field, String before, String after)
            throws IOException {
        String line = String.join("\t", LocalDateTime.now().toString(), kind, path, field, before, after)
                .replace("\n", " ") + "\n";
        Files.writeString(DIR.resolve("journal.tsv"), line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static int count(Map<String, List<Item>> m) {
        int n = 0;
        for (List<Item> l : m.values()) n += l.size();
        return n;
    }

    private static Set<String> csv(String s, boolean lowercase) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null) return out;
        for (String p : s.split(",")) {
            String v = p.trim();
            if (!v.isEmpty()) out.add(lowercase ? v.toLowerCase() : v);
        }
        return out;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static void log(String fmt, Object... args) {
        System.out.println("[OT] Réparation de la casse : " + String.format(fmt, args));
    }
}
