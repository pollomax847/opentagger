package com.opentagger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.Semaphore;
import java.util.logging.Logger;

/**
 * Intégration Essentia (Music Technology Group, UPF Barcelona).
 *
 * Requiert : essentia_streaming_extractor_music dans le PATH, appelé comme fpcalc pour AcoustID :
 *   essentia_streaming_extractor_music <fichier> <sortie.json>
 *
 * Sur la machine Linux, ce nom est un petit lanceur (~/.local/bin) vers
 * ~/.local/share/essentia/opentagger_essentia.py (essentia-tensorflow + modèles MusiCNN) : le
 * binaire statique officiel n'a pas Gaia et ne calcule donc AUCUN mood (installé le 2026-12-07,
 * quand Last.fm s'est mis à refuser la clé — « Pro Required » — et que le mood manquait sur plus
 * de la moitié des fichiers enregistrés).
 *
 * Champs lus :
 *   - rhythm.bpm                    → TagInfo.bpm / fbpm
 *   - tonal.key_key + key_scale     → TagInfo.initialKey
 *   - highlevel.mood_*              → TagInfo.mood* (« happy »/« non_happy »…)
 *   - highlevel.danceability        → TagInfo.moodDanceability
 *   - highlevel.voice_instrumental  → TagInfo.moodInstrumental
 *   - la plus probable des humeurs happy/sad/relaxed/aggressive/party → TagInfo.mood, SEULEMENT
 *     s'il est encore vide (une humeur trouvée par MusicBrainz/Discogs reste), avec le même
 *     vocabulaire que MoodClassifier (Happy, Sad, Relaxed, Aggressive, Party).
 */
public class EssentiaClient {

    private static final Logger LOG = Logger.getLogger(EssentiaClient.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Une analyse = un processus Python + TensorFlow (~0,9 Go, ~20 s de calcul) et TaggingWorker
     *  tourne sur batch.threads fils (12 ici) : sans limite, 12 analyses à la fois prendraient
     *  ~11 Go de mémoire sur une machine partagée avec Plex/Lidarr. */
    private static final Semaphore SLOTS =
            new Semaphore(Math.max(1, Config.get().num("audio.essentia_parallel", 2)));

    /** Humeurs binaires d'Essentia → libellé du champ MOOD (vocabulaire de MoodClassifier). */
    private static final String[][] MOOD_LABELS = {
        {"mood_happy", "happy", "Happy"},
        {"mood_sad", "sad", "Sad"},
        {"mood_relaxed", "relaxed", "Relaxed"},
        {"mood_aggressive", "aggressive", "Aggressive"},
        {"mood_party", "party", "Party"},
    };

    private final String binary;

    public EssentiaClient() {
        this.binary = Config.get().str("audio.essentia_path", "essentia_streaming_extractor_music");
    }

    // ── Analyse d'un fichier ─────────────────────────────────────────────────

    /** Raison renvoyée par {@link #analyzeIfFree} quand toutes les places sont prises. */
    public static final String BUSY = "toutes les places sont prises";

    /** @return {@code null} si l'analyse a abouti, sinon la raison de l'échec (pour le journal :
     *  un échec silencieux ressemblerait à « Essentia ne trouve aucune humeur »). */
    public String analyze(String filePath, TagInfo info) {
        return analyze(filePath, info, true);
    }

    /**
     * Comme {@link #analyze}, mais sans attendre une place : renvoie {@link #BUSY} si elles sont
     * toutes prises. Pour l'identification (2026-12-09) : la Passe complète occupait les 2 places en
     * continu, et chaque fichier à identifier attendait 221 s en moyenne la sienne (541 s par fichier
     * contre 180 s avant Essentia). L'humeur d'un fichier sauté vient ensuite de la Passe complète, qui
     * reprend tout fichier sans humeur.
     */
    public String analyzeIfFree(String filePath, TagInfo info) {
        return analyze(filePath, info, false);
    }

    private String analyze(String filePath, TagInfo info, boolean waitForSlot) {
        Path tmp = null;
        boolean held = false;
        try {
            if (waitForSlot) SLOTS.acquire();
            else if (!SLOTS.tryAcquire()) return BUSY;
            held = true;
            tmp = Files.createTempFile("opentagger_essentia_", ".json");
            StringBuilder output = new StringBuilder();
            int exit = runEssentia(filePath, tmp.toString(), output);
            if (exit != 0) {
                String why = exit == -1 ? "délai de 120 s dépassé"
                        : "code " + exit + lastLine(output);
                LOG.fine("Essentia " + why + " pour " + filePath);
                return why;
            }
            JsonNode root = MAPPER.readTree(tmp.toFile());
            extractFields(root, info);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrompu";
        } catch (Exception e) {
            LOG.fine("Essentia erreur : " + e.getMessage());
            return e.getClass().getSimpleName() + " : " + e.getMessage();
        } finally {
            if (held) SLOTS.release();
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    private static String lastLine(CharSequence output) {
        String[] lines = output.toString().strip().split("\\R");
        String last = lines.length == 0 ? "" : lines[lines.length - 1].strip();
        if (last.isEmpty()) return "";
        return " — " + (last.length() > 160 ? last.substring(0, 160) + "…" : last);
    }

    private int runEssentia(String inputFile, String outputFile, StringBuilder output) throws Exception {
        // Timeout 120s pour éviter le blocage infini sur les fichiers corrompus
        ProcessBuilder pb = new ProcessBuilder(binary, inputFile, outputFile);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (output) {
                        if (output.length() > 4000) output.delete(0, output.length() - 2000);
                        output.append(line).append('\n');
                    }
                }
            } catch (Exception ignored) {}
        });
        boolean done = proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS);
        if (!done) {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
            LOG.warning("Essentia timeout sur " + inputFile);
            return -1;
        }
        drainer.join(5000);
        return proc.exitValue();
    }

    // ── Extraction des champs depuis le JSON ─────────────────────────────────

    static void extractFields(JsonNode root, TagInfo info) {
        // ── Rythme ────────────────────────────────────────────────────────
        JsonNode rhythm = root.path("rhythm");
        if (!rhythm.isMissingNode()) {
            double bpm = rhythm.path("bpm").asDouble(0);
            if (bpm > 0) {
                info.bpm  = String.valueOf((int) Math.round(bpm));
                info.fbpm = String.format(java.util.Locale.ROOT, "%.4f", bpm); // jamais « 91,9961 » (locale fr)
            }
        }

        // ── Tonalité ──────────────────────────────────────────────────────
        JsonNode tonal = root.path("tonal");
        if (!tonal.isMissingNode()) {
            String key   = JsonText.of(tonal.path("key_key"), "");
            String scale = JsonText.of(tonal.path("key_scale"), "");
            if (!key.isBlank()) {
                // ex: "C" + "minor" → "Cm", "F#" + "major" → "F#"
                info.initialKey = scale.equalsIgnoreCase("minor") ? key + "m" : key;
            }
        }

        // ── Mood (nécessite essentia-tensorflow + modèles) ─────────────────
        JsonNode hl = root.path("highlevel");
        if (hl.isMissingNode()) return;

        info.moodAggressive  = topClass(hl, "mood_aggressive");
        info.moodAcoustic    = topClass(hl, "mood_acoustic");
        info.moodElectronic  = topClass(hl, "mood_electronic");
        info.moodHappy       = topClass(hl, "mood_happy");
        info.moodParty       = topClass(hl, "mood_party");
        info.moodRelaxed     = topClass(hl, "mood_relaxed");
        info.moodSad         = topClass(hl, "mood_sad");
        info.moodDanceability = topClass(hl, "danceability");
        info.moodInstrumental = topClass(hl, "voice_instrumental");

        // Humeur générale : seulement si aucune source (MB/Discogs/Last.fm) ne l'a trouvée. Pas de
        // moods_mirex : ses classes (« Cluster1 »… ou « passionate, rousing, confident… ») ne sont
        // pas des libellés lisibles dans un lecteur.
        if (info.mood == null || info.mood.isBlank()) {
            String label = moodLabel(hl);
            if (!label.isBlank()) info.mood = label;
        }

        // Valence et arousal si disponibles (Essentia 2.1+ avec VA model)
        String valence = topClass(hl, "mood_valence");
        String arousal = topClass(hl, "mood_arousal");
        if (!valence.isBlank()) info.moodValence = valence;
        if (!arousal.isBlank()) info.moodArousal = arousal;
    }

    // ── Passe complète : ne compléter que ce qui manque ─────────────────────

    /** Champs que l'écoute peut compléter (bpm/fbpm vont ensemble, voir fillBlanks()). */
    private static final String[] HEARD_FIELDS = {
        "initialKey", "mood", "moodAggressive", "moodAcoustic", "moodElectronic", "moodHappy",
        "moodParty", "moodRelaxed", "moodSad", "moodDanceability", "moodInstrumental",
    };

    /**
     * La Passe complète doit-elle écouter ce fichier ? Seulement si l'humeur manque à la fois dans
     * le résultat en cours et sur le disque, et qu'Essentia n'est jamais passé dessus (mood_happy
     * vide) : TaggingWorker analyse déjà chaque fichier qu'il identifie, inutile de recommencer
     * ~20 s plus tard pour retrouver la même absence d'humeur.
     *
     * @param onDisk tags actuels du fichier ({@code null} = illisibles : on écoute quand même)
     */
    public static boolean needsListening(TagInfo ti, TagInfo onDisk) {
        if (!blank(ti.mood) || !blank(ti.moodHappy)) return false;
        return onDisk == null || (blank(onDisk.mood) && blank(onDisk.moodHappy));
    }

    /**
     * Recopie dans {@code into} ce qu'Essentia a entendu ({@code heard}), champ par champ, seulement
     * là où {@code into} ET le fichier ({@code onDisk}, peut être {@code null}) sont vides : un BPM
     * ou une tonalité déjà posés par un autre outil (OneTagger, logiciel de DJ…) restent intacts.
     * bpm et fbpm vont ensemble — jamais un fbpm de 91,9961 à côté d'un bpm de 128 venu d'ailleurs.
     *
     * @return les noms des champs complétés (vide si aucun)
     */
    public static java.util.List<String> fillBlanks(TagInfo heard, TagInfo into, TagInfo onDisk) {
        java.util.List<String> filled = new java.util.ArrayList<>();
        if (blank(into.bpm) && (onDisk == null || blank(onDisk.bpm)) && !blank(heard.bpm)) {
            into.bpm = heard.bpm;
            if (blank(into.fbpm)) into.fbpm = heard.fbpm;
            filled.add("bpm");
        }
        for (String name : HEARD_FIELDS) {
            try {
                java.lang.reflect.Field f = TagInfo.class.getField(name);
                String v = (String) f.get(heard);
                if (blank(v) || !blank((String) f.get(into))) continue;
                if (onDisk != null && !blank((String) f.get(onDisk))) continue;
                f.set(into, v);
                filled.add(name);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);   // nom de champ faux = erreur de programmation
            }
        }
        return filled;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /**
     * L'humeur la plus probable parmi happy/sad/relaxed/aggressive/party, si au moins un modèle
     * la juge plus probable que son contraire (probabilité de la classe positive ≥ 0,5) ; sinon
     * {@code ""} — mieux vaut pas d'humeur qu'une humeur que tous les modèles rejettent.
     */
    static String moodLabel(JsonNode hl) {
        String best = "";
        double bestP = 0.5;
        for (String[] m : MOOD_LABELS) {
            JsonNode all = hl.path(m[0]).path("all");
            if (!all.has(m[1])) continue;
            double p = all.path(m[1]).asDouble(0);
            if (p >= bestP) { bestP = p; best = m[2]; }
        }
        return best;
    }

    /**
     * Extrait la classe dominante d'un descripteur highlevel.
     * Format JSON : {"value": "aggressive", "probability": 0.87, ...}
     */
    private static String topClass(JsonNode hl, String key) {
        JsonNode node = hl.path(key);
        if (node.isMissingNode()) return "";
        return JsonText.of(node.path("value"), "").trim();
    }

    // ── Disponibilité ────────────────────────────────────────────────────────

    public boolean isAvailable() {
        try {
            Process p = new ProcessBuilder(binary, "--help")
                    .redirectErrorStream(true)
                    .start();
            p.getInputStream().transferTo(OutputStream.nullOutputStream());
            boolean done = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return false; }
            return true; // l'absence de binaire lève une IOException
        } catch (IOException e) {
            return false;
        } catch (Exception e) {
            return true; // s'il tourne = disponible
        }
    }

    public static boolean isOnPath() {
        String binary = Config.get().str("audio.essentia_path", "essentia_streaming_extractor_music");
        try {
            // "which" sur Linux/macOS, "where" sur Windows
            String finder = System.getProperty("os.name","").toLowerCase().contains("win") ? "where" : "which";
            Process p = new ProcessBuilder(finder, binary)
                    .redirectErrorStream(true)
                    .start();
            p.getInputStream().transferTo(OutputStream.nullOutputStream());
            boolean done = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception e) { return false; }
    }
}
