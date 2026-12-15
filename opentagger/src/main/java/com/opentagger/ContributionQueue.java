package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Contributions envoyées toutes seules après l'enregistrement, par lots — comme Picard, qui garde l'empreinte calculée au
 * scan et envoie d'un coup tout ce qui attend (demande utilisateur du 2026-12-10 : « l'envoi de contribution à MusicBrainz ne
 * se fait pas comme Picard […] je dois choisir un seul audio pour que cela fonctionne »).
 *
 * <ul>
 * <li><b>AcoustID</b> : l'empreinte calculée pendant l'identification (TaggingWorker la garde dans le résultat), reliée à
 * l'enregistrement retenu. Seulement quand cet enregistrement a été établi SANS AcoustID — par l'écoute Shazam
 * ({@code songrec}) ou le TOC du CD ({@code discid}) — et que sa durée MusicBrainz colle à celle du fichier (±30 s, règle de
 * Picard). Une identification par le texte n'est jamais envoyée : elle n'a rien vérifié et polluerait la base de faux liens.
 * Avant l'envoi, AcoustIdSubmitter vérifie qu'AcoustID ne relie pas déjà l'empreinte à cet enregistrement.</li>
 * <li><b>MusicBrainz</b> (connexion OAuth) : tags (genre, humeur), note et ajout à la collection, regroupés en une requête
 * par lot. Fichier par fichier, MusicBrainz répondait « 503 serveur occupé » à un tiers des envois (360 sur 1 192 le
 * 2026-12-10) et ils étaient perdus.</li>
 * </ul>
 *
 * Les files sont gardées sur le disque ({@code ~/.opentagger/acoustid_a_envoyer.jsonl}, {@code musicbrainz_a_envoyer.jsonl}) :
 * un arrêt de l'appli ou une panne réseau ne perd rien, l'envoi reprend plus tard (attente doublée jusqu'à 15 min).
 */
public final class ContributionQueue {

    private ContributionQueue() {}

    static final String FP_FILE = "acoustid_a_envoyer.jsonl";
    static final String MB_FILE = "musicbrainz_a_envoyer.jsonl";
    static final int PER_FLUSH = 100;
    private static final Set<String> SOURCES_SENT_TO_ACOUSTID = Set.of(MetadataCache.SOURCE_SONGREC, MetadataCache.SOURCE_DISCID);

    record FpItem(long id, String path, String fingerprint, int durationSec, String recordingMbid) {}
    record MbItem(long id, String recordingMbid, List<String> tags, int stars, String releaseMbid) {}

    /** Les envois réels (remplacés dans les tests). */
    interface Sender {
        AcoustIdSubmitter.BatchOutcome acoustId(List<AcoustIdSubmitter.Fingerprinted> items) throws Exception;
        void mbTags(Map<String, List<String>> byRecording) throws Exception;
        void mbRatings(Map<String, Integer> byRecording) throws Exception;
        void mbCollection(List<String> releases) throws Exception;
    }

    private static final Object LOCK = new Object();
    private static final List<FpItem> FP = new ArrayList<>();
    private static final List<MbItem> MB = new ArrayList<>();
    private static boolean loaded;
    private static Path dirOverride;
    private static Sender senderOverride;
    private static Sender realSender;
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() * 1000);
    private static final AtomicBoolean FLUSHING = new AtomicBoolean();
    private static ScheduledExecutorService timer;
    private static long fpRetryAt, mbRetryAt, fpDelayMs, mbDelayMs;
    private static final ObjectMapper JSON = new ObjectMapper();

    // ── Mise en file, à l'enregistrement ──────────────────────────────────────────────────────────────────────────

    /**
     * Appelé par TagEnrichment.saveEntry une fois le fichier écrit. {@code input} : le résultat à enregistrer,
     * {@code written} : ce qui a été écrit (sans l'empreinte si l'option de l'enregistrer dans le fichier est coupée).
     */
    public static void offerSaved(File file, TagInfo input, TagInfo written, Consumer<String> log) {
        String mbid = nonBlank(written.recordingMbid, input.recordingMbid).trim();
        if (mbid.isBlank()) return;
        boolean queued = false;

        if (acoustIdReady()
                && fingerprintWorthSending(nonBlank(written.identificationSource, input.identificationSource),
                        nonBlank(written.acoustidFingerprint, input.acoustidFingerprint),
                        written.durationSec > 0 ? written.durationSec : input.durationSec,
                        written.mbDurationSec > 0 ? written.mbDurationSec : input.mbDurationSec)) {
            enqueue(new FpItem(IDS.incrementAndGet(), file.getAbsolutePath(),
                    nonBlank(written.acoustidFingerprint, input.acoustidFingerprint),
                    written.durationSec > 0 ? written.durationSec : input.durationSec, mbid));
            log.accept("AcoustID : empreinte mise en file d'envoi (envoi groupé)");
            queued = true;
        }

        if (!Config.get().str("mb.oauth.token", "").isBlank()) {
            List<String> tags = TagEnrichment.mbTagNames(written);
            int stars = TagEnrichment.parseStars(written.rating);
            String release = Config.get().mbCollectionId().isBlank() ? "" : nonBlank(written.releaseMbid, input.releaseMbid);
            if (!tags.isEmpty() || stars > 0 || !release.isBlank()) {
                enqueue(new MbItem(IDS.incrementAndGet(), mbid, tags, stars, release));
                log.accept("MB : " + (tags.isEmpty() ? "" : "tags " + tags + " ") + (stars > 0 ? "note " + stars + " " : "")
                        + (release.isBlank() ? "" : "collection ") + "mis en file d'envoi (envoi groupé)");
                queued = true;
            }
        }
        if (queued) start();
    }

    /** Envoyer cette empreinte à AcoustID ? Seulement un enregistrement établi sans AcoustID, de la même durée (±30 s). */
    static boolean fingerprintWorthSending(String source, String fingerprint, int durationSec, int mbDurationSec) {
        if (fingerprint == null || fingerprint.isBlank() || durationSec <= 0 || mbDurationSec <= 0) return false;
        if (IdCase.fingerprintDamaged(fingerprint)) return false;   // passée par un correcteur de majuscules : illisible
        if (source == null || !SOURCES_SENT_TO_ACOUSTID.contains(source)) return false;
        return Math.abs(durationSec - mbDurationSec) <= 30;
    }

    private static boolean acoustIdReady() {
        return Config.get().bool("acoustid.auto_submit", true)
                && !Config.get().acoustidKey().isBlank()
                && !Config.get().str("acoustid.user_token", "").isBlank();
    }

    static void enqueue(FpItem item) {
        synchronized (LOCK) {
            ensureLoaded();
            FP.add(item);
            append(FP_FILE, fpJson(item));
        }
    }

    static void enqueue(MbItem item) {
        synchronized (LOCK) {
            ensureLoaded();
            MB.add(item);
            append(MB_FILE, mbJson(item));
        }
    }

    // ── Envoi ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Envoi automatique, une fois par minute tant que quelque chose attend (lancé au démarrage et à la première mise en file). */
    public static synchronized void start() {
        if (timer != null) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Contributions");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try { flush(false); }
            catch (Throwable t) { System.out.println("[OT] Contributions : envoi en échec — " + t); }
        }, 60, 60, TimeUnit.SECONDS);
    }

    /** Bouton « Soumettre fingerprint AcoustID » sans sélection : envoie tout de suite ce qui attend (attente ignorée). */
    public static void flushNowAsync(Consumer<String> done) {
        Thread.ofVirtual().start(() -> {
            String msg = flush(true);
            done.accept(msg != null ? msg : FLUSHING.get()
                    ? "Contributions : envoi déjà en cours"
                    : "Contributions : rien en attente — les empreintes partent toutes seules après chaque enregistrement");
        });
    }

    public static int pendingFingerprints() { synchronized (LOCK) { ensureLoaded(); return FP.size(); } }
    public static int pendingMusicBrainz()  { synchronized (LOCK) { ensureLoaded(); return MB.size(); } }

    /** Un passage : jusqu'à {@link #PER_FLUSH} empreintes et autant de contributions MusicBrainz. Résumé, ou null si rien. */
    static String flush(boolean force) {
        if (!FLUSHING.compareAndSet(false, true)) return null;
        try {
            String a = flushAcoustId(force), b = flushMusicBrainz(force);
            if (a == null) return b;
            return b == null ? a : a + " · " + b;
        } finally {
            FLUSHING.set(false);
        }
    }

    private static String flushAcoustId(boolean force) {
        List<FpItem> batch;
        synchronized (LOCK) {
            ensureLoaded();
            if (FP.isEmpty() || (!force && System.currentTimeMillis() < fpRetryAt)) return null;
            batch = new ArrayList<>(FP.subList(0, Math.min(PER_FLUSH, FP.size())));
        }
        List<AcoustIdSubmitter.Fingerprinted> items = new ArrayList<>();
        for (FpItem i : batch)
            items.add(new AcoustIdSubmitter.Fingerprinted(i.id(), i.path(), i.fingerprint(), i.durationSec(), i.recordingMbid()));
        AcoustIdSubmitter.BatchOutcome out;
        try { out = sender().acoustId(items); }
        catch (Exception e) { out = new AcoustIdSubmitter.BatchOutcome(List.of(), String.valueOf(e.getMessage())); }

        Set<Long> settled = new HashSet<>();
        int sent = 0, known = 0, refused = 0;
        List<String> refusals = new ArrayList<>();
        for (AcoustIdSubmitter.Sent s : out.sent()) {
            settled.add(s.id());
            if (s.done() && s.skipped()) known++;
            else if (s.done()) sent++;
            else { refused++; if (refusals.size() < 3) refusals.add(s.message()); }
        }
        int left;
        synchronized (LOCK) {
            FP.removeIf(i -> settled.contains(i.id()));
            rewrite(FP_FILE, FP.stream().map(ContributionQueue::fpJson).toList());
            left = FP.size();
            if (out.requestError() != null) {
                fpDelayMs = fpDelayMs == 0 ? 60_000 : Math.min(15 * 60_000, fpDelayMs * 2);
                fpRetryAt = System.currentTimeMillis() + fpDelayMs;
            } else { fpDelayMs = 0; fpRetryAt = 0; }
        }
        String msg = "AcoustID : " + sent + " empreinte(s) envoyée(s)"
                + (known > 0 ? ", " + known + " déjà connue(s) d'AcoustID (rien à envoyer)" : "")
                + (refused > 0 ? ", " + refused + " refusée(s) " + refusals : "")
                + (out.requestError() != null
                        ? " — envoi interrompu (" + out.requestError() + "), nouvel essai dans " + Math.max(1, fpDelayMs / 60_000) + " min"
                        : "")
                + " — " + left + " en attente";
        System.out.println("[OT] " + msg);
        return msg;
    }

    private static String flushMusicBrainz(boolean force) {
        List<MbItem> batch;
        synchronized (LOCK) {
            ensureLoaded();
            if (MB.isEmpty() || (!force && System.currentTimeMillis() < mbRetryAt)) return null;
            if (Config.get().str("mb.oauth.token", "").isBlank()) return null;     // pas connecté : on garde tout
            batch = new ArrayList<>(MB.subList(0, Math.min(PER_FLUSH, MB.size())));
        }
        MbOutcome out = sendMb(batch, sender());
        int left;
        synchronized (LOCK) {
            MB.removeIf(i -> out.settled().contains(i.id()));
            rewrite(MB_FILE, MB.stream().map(ContributionQueue::mbJson).toList());
            left = MB.size();
            if (out.retryError() != null) {
                mbDelayMs = mbDelayMs == 0 ? 60_000 : Math.min(15 * 60_000, mbDelayMs * 2);
                mbRetryAt = System.currentTimeMillis() + mbDelayMs;
            } else { mbDelayMs = 0; mbRetryAt = 0; }
        }
        int ok = out.settled().size() - out.dropped().size();
        String msg = "MusicBrainz : " + ok + " enregistrement(s) envoyé(s) (tags, notes, collection)"
                + (out.dropped().isEmpty() ? "" : ", " + out.dropped().size() + " refusé(s) " + out.dropped().subList(0, Math.min(3, out.dropped().size())))
                + (out.retryError() != null
                        ? " — envoi interrompu (" + abbreviate(out.retryError()) + "), nouvel essai dans " + Math.max(1, mbDelayMs / 60_000) + " min"
                        : "")
                + " — " + left + " en attente";
        System.out.println("[OT] " + msg);
        return msg;
    }

    /** {@code settled} : retirés de la file (envoyés ou refusés pour eux-mêmes) ; {@code retryError} : à réessayer plus tard. */
    record MbOutcome(Set<Long> settled, List<String> dropped, String retryError) {}

    /** Envoie un lot ; un refus 400/404 est isolé en coupant le lot en deux (un seul enregistrement fautif n'arrête pas les
     *  autres), un 503/429/5xx, un 401 ou une panne réseau arrête tout pour réessayer plus tard. */
    static MbOutcome sendMb(List<MbItem> items, Sender s) {
        Set<Long> settled = new HashSet<>();
        List<String> dropped = new ArrayList<>();
        String err = sendMbPart(items, s, settled, dropped);
        return new MbOutcome(settled, dropped, err);
    }

    private static String sendMbPart(List<MbItem> items, Sender s, Set<Long> settled, List<String> dropped) {
        if (items.isEmpty()) return null;
        try {
            sendMbOnce(items, s);
            for (MbItem i : items) settled.add(i.id());
            return null;
        } catch (MusicBrainzOAuth.HttpError e) {
            if (e.status != 400 && e.status != 404) return e.getMessage();
            if (items.size() == 1) {
                settled.add(items.get(0).id());
                dropped.add(items.get(0).recordingMbid() + " (HTTP " + e.status + ")");
                return null;
            }
            int half = items.size() / 2;
            String first = sendMbPart(items.subList(0, half), s, settled, dropped);
            if (first != null) return first;
            return sendMbPart(items.subList(half, items.size()), s, settled, dropped);
        } catch (Exception e) {
            return String.valueOf(e.getMessage());
        }
    }

    /** Un lot = au plus trois requêtes : tags de tous les enregistrements, notes, parutions de la collection. */
    static void sendMbOnce(List<MbItem> items, Sender s) throws Exception {
        Map<String, LinkedHashMap<String, String>> tags = new LinkedHashMap<>();
        Map<String, Integer> ratings = new LinkedHashMap<>();
        LinkedHashSet<String> releases = new LinkedHashSet<>();
        for (MbItem i : items) {
            for (String t : i.tags())
                tags.computeIfAbsent(i.recordingMbid(), k -> new LinkedHashMap<>())
                    .putIfAbsent(t.toLowerCase(java.util.Locale.ROOT), t);
            if (i.stars() > 0) ratings.put(i.recordingMbid(), i.stars());
            if (!i.releaseMbid().isBlank()) releases.add(i.releaseMbid());
        }
        Map<String, List<String>> tagLists = new LinkedHashMap<>();
        tags.forEach((rec, m) -> tagLists.put(rec, new ArrayList<>(m.values())));
        if (!tagLists.isEmpty()) s.mbTags(tagLists);
        if (!ratings.isEmpty())  s.mbRatings(ratings);
        if (!releases.isEmpty()) s.mbCollection(new ArrayList<>(releases));
    }

    private static Sender sender() {
        if (senderOverride != null) return senderOverride;
        synchronized (ContributionQueue.class) {
            if (realSender == null) realSender = new RealSender();
            return realSender;
        }
    }

    /** Vrais envois : AcoustIdSubmitter, MusicBrainzOAuth — une requête MusicBrainz par seconde au plus. */
    private static final class RealSender implements Sender {
        private final AcoustIdSubmitter acoustId = new AcoustIdSubmitter();
        private final MusicBrainzOAuth oauth = new MusicBrainzOAuth();
        private long lastMbRequest;

        @Override public AcoustIdSubmitter.BatchOutcome acoustId(List<AcoustIdSubmitter.Fingerprinted> items) throws Exception {
            return acoustId.submitFingerprinted(items);
        }
        @Override public void mbTags(Map<String, List<String>> byRecording) throws Exception {
            pace();
            oauth.submitUserTagsBatch(byRecording, Config.get().str("mb.oauth.token", ""));
        }
        @Override public void mbRatings(Map<String, Integer> byRecording) throws Exception {
            pace();
            oauth.submitRatingsBatch(byRecording, Config.get().str("mb.oauth.token", ""));
        }
        @Override public void mbCollection(List<String> releases) throws Exception {
            String collection = Config.get().mbCollectionId();
            if (collection.isBlank()) return;
            for (int i = 0; i < releases.size(); i += 200) {
                pace();
                oauth.addReleasesToCollection(collection, releases.subList(i, Math.min(releases.size(), i + 200)),
                        Config.get().str("mb.oauth.token", ""));
            }
        }
        private void pace() throws InterruptedException {
            long wait = lastMbRequest + 1_100 - System.currentTimeMillis();
            if (wait > 0) Thread.sleep(wait);
            lastMbRequest = System.currentTimeMillis();
        }
    }

    // ── Fichiers ───────────────────────────────────────────────────────────────────────────────────────────────────

    private static Path dir() {
        return dirOverride != null ? dirOverride : Paths.get(Config.configDir());
    }

    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        for (String line : readLines(FP_FILE)) {
            try {
                JsonNode n = JSON.readTree(line);
                FP.add(new FpItem(IDS.incrementAndGet(), n.path("path").asText(""), n.path("fp").asText(""),
                        n.path("dur").asInt(0), n.path("mbid").asText("")));
            } catch (Exception ignored) {}
        }
        for (String line : readLines(MB_FILE)) {
            try {
                JsonNode n = JSON.readTree(line);
                List<String> tags = new ArrayList<>();
                for (JsonNode t : n.path("tags")) tags.add(t.asText(""));
                MB.add(new MbItem(IDS.incrementAndGet(), n.path("mbid").asText(""), tags, n.path("stars").asInt(0),
                        n.path("release").asText("")));
            } catch (Exception ignored) {}
        }
        FP.removeIf(i -> i.fingerprint().isBlank() || i.recordingMbid().isBlank() || i.durationSec() <= 0);
        MB.removeIf(i -> i.recordingMbid().isBlank());
    }

    private static List<String> readLines(String name) {
        Path f = dir().resolve(name);
        try {
            if (!Files.isRegularFile(f)) return List.of();
            return Files.readAllLines(f, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        } catch (Exception e) {
            System.out.println("[OT] Contributions : " + f + " illisible — " + e.getMessage());
            return List.of();
        }
    }

    private static void append(String name, String line) {
        Path f = dir().resolve(name);
        try {
            Files.writeString(f, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.out.println("[OT] Contributions : " + f + " non écrit — " + e.getMessage());
        }
    }

    private static void rewrite(String name, List<String> lines) {
        Path f = dir().resolve(name);
        try {
            if (lines.isEmpty()) { Files.deleteIfExists(f); return; }
            Path tmp = f.resolveSibling(name + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            System.out.println("[OT] Contributions : " + f + " non mis à jour — " + e.getMessage());
        }
    }

    private static String fpJson(FpItem i) {
        ObjectNode n = JSON.createObjectNode();
        n.put("path", i.path()).put("fp", i.fingerprint()).put("dur", i.durationSec()).put("mbid", i.recordingMbid());
        return n.toString();
    }

    private static String mbJson(MbItem i) {
        ObjectNode n = JSON.createObjectNode();
        n.put("mbid", i.recordingMbid());
        ArrayNode tags = n.putArray("tags");
        i.tags().forEach(tags::add);
        n.put("stars", i.stars()).put("release", i.releaseMbid());
        return n.toString();
    }

    private static String nonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b == null ? "" : b;
    }

    private static String abbreviate(String s) {
        return s == null ? "" : s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    // ── Tests ──────────────────────────────────────────────────────────────────────────────────────────────────────

    static void useForTests(Path dir, Sender sender) {
        synchronized (LOCK) {
            dirOverride = dir;
            senderOverride = sender;
            FP.clear();
            MB.clear();
            loaded = false;
            fpRetryAt = mbRetryAt = fpDelayMs = mbDelayMs = 0;
        }
    }
}
