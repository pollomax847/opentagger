package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;
import org.junit.Test;

/** Essentia remplit les humeurs depuis que Last.fm refuse la clé (2026-12-07). */
public class EssentiaClientTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static String head(String name, String pos, String neg, double p) {
        String value = p >= 0.5 ? pos : neg;
        return "\"" + name + "\": {\"value\": \"" + value + "\", \"probability\": " + Math.max(p, 1 - p)
                + ", \"all\": {\"" + pos + "\": " + p + ", \"" + neg + "\": " + (1 - p) + "}}";
    }

    /** Sortie réelle du lanceur sur « Love All » (Drake), arrondie. */
    private static JsonNode loveAll() throws Exception {
        return M.readTree("{\"rhythm\": {\"bpm\": 91.996}, \"tonal\": {\"key_key\": \"C#\", \"key_scale\": \"minor\"},"
                + "\"highlevel\": {"
                + head("mood_happy", "happy", "non_happy", 0.39) + ","
                + head("mood_sad", "sad", "non_sad", 0.03) + ","
                + head("mood_relaxed", "relaxed", "non_relaxed", 0.11) + ","
                + head("mood_aggressive", "aggressive", "not_aggressive", 0.68) + ","
                + head("mood_party", "party", "non_party", 0.81) + ","
                + head("mood_acoustic", "acoustic", "non_acoustic", 0.03) + ","
                + head("mood_electronic", "electronic", "non_electronic", 0.77) + ","
                + head("danceability", "danceable", "not_danceable", 0.95) + ","
                + head("voice_instrumental", "voice", "instrumental", 0.82) + ","
                + "\"moods_mirex\": {\"value\": \"Cluster1\", \"probability\": 0.6}}}");
    }

    @Test public void theMostLikelyMoodBecomesTheMoodField() throws Exception {
        TagInfo t = new TagInfo();
        EssentiaClient.extractFields(loveAll(), t);
        assertEquals("Party", t.mood);
        assertEquals("party", t.moodParty);
        assertEquals("aggressive", t.moodAggressive);
        assertEquals("non_happy", t.moodHappy);
        assertEquals("danceable", t.moodDanceability);
        assertEquals("voice", t.moodInstrumental);
        assertEquals("92", t.bpm);
        assertEquals("91.9960", t.fbpm);
        assertEquals("C#m", t.initialKey);
    }

    @Test public void aMoodFoundByMusicBrainzOrDiscogsIsKept() throws Exception {
        TagInfo t = new TagInfo();
        t.mood = "Romantic";
        EssentiaClient.extractFields(loveAll(), t);
        assertEquals("Romantic", t.mood);
        assertEquals("party", t.moodParty);
    }

    @Test public void noMoodWhenEveryModelRejectsItsMood() throws Exception {
        JsonNode hl = M.readTree("{"
                + head("mood_happy", "happy", "non_happy", 0.2) + ","
                + head("mood_sad", "sad", "non_sad", 0.45) + ","
                + head("mood_relaxed", "relaxed", "non_relaxed", 0.1) + ","
                + head("mood_aggressive", "aggressive", "not_aggressive", 0.3) + ","
                + head("mood_party", "party", "non_party", 0.49) + "}");
        assertEquals("", EssentiaClient.moodLabel(hl));
    }

    @Test public void theMirexClusterIsNeverWrittenAsTheMood() throws Exception {
        TagInfo t = new TagInfo();
        EssentiaClient.extractFields(M.readTree("{\"highlevel\": {\"moods_mirex\": {\"value\": \"Cluster1\"}}}"), t);
        assertEquals("", t.mood);
    }

    // ── Passe complète ───────────────────────────────────────────────────────

    private static TagInfo heard() throws Exception {
        TagInfo h = new TagInfo();
        EssentiaClient.extractFields(loveAll(), h);
        return h;
    }

    @Test public void theCompletionPassOnlyFillsWhatIsMissingEverywhere() throws Exception {
        TagInfo ti = new TagInfo();
        TagInfo disk = new TagInfo();
        disk.bpm = "128";            // posé par un autre outil (OneTagger…)
        disk.initialKey = "8A";
        java.util.List<String> filled = EssentiaClient.fillBlanks(heard(), ti, disk);
        assertEquals("", ti.bpm);
        assertEquals("", ti.fbpm);
        assertEquals("", ti.initialKey);
        assertEquals("Party", ti.mood);
        assertEquals("party", ti.moodParty);
        assertEquals("voice", ti.moodInstrumental);
        assertEquals(false, filled.contains("bpm"));
        assertEquals(true, filled.contains("mood"));
    }

    @Test public void bpmAndFbpmAreFilledTogether() throws Exception {
        TagInfo ti = new TagInfo();
        java.util.List<String> filled = EssentiaClient.fillBlanks(heard(), ti, null);
        assertEquals("92", ti.bpm);
        assertEquals("91.9960", ti.fbpm);
        assertEquals("C#m", ti.initialKey);
        assertEquals(true, filled.contains("bpm"));
    }

    @Test public void aValueAlreadyInTheResultIsKept() throws Exception {
        TagInfo ti = new TagInfo();
        ti.moodHappy = "happy";
        ti.bpm = "93";
        EssentiaClient.fillBlanks(heard(), ti, ti);
        assertEquals("happy", ti.moodHappy);
        assertEquals("93", ti.bpm);
        assertEquals("", ti.fbpm);
        assertEquals("Party", ti.mood);
    }

    @Test public void identificationDoesNotWaitWhenEverySlotIsTaken() throws Exception {
        java.lang.reflect.Field f = EssentiaClient.class.getDeclaredField("SLOTS");
        f.setAccessible(true);
        java.util.concurrent.Semaphore slots = (java.util.concurrent.Semaphore) f.get(null);
        int taken = slots.drainPermits();
        try {
            TagInfo t = new TagInfo();
            long t0 = System.nanoTime();
            assertEquals(EssentiaClient.BUSY, new EssentiaClient().analyzeIfFree("/nonexistent.mp3", t));
            assertEquals(true, System.nanoTime() - t0 < 1_000_000_000L);
            assertEquals("", t.mood);
        } finally {
            slots.release(taken);
        }
    }

    @Test public void aFileIsListenedToOnlyWhenItHasNoMoodAndWasNeverAnalysed() {
        TagInfo empty = new TagInfo();
        assertEquals(true, EssentiaClient.needsListening(empty, null));
        assertEquals(true, EssentiaClient.needsListening(empty, new TagInfo()));

        TagInfo analysed = new TagInfo();
        analysed.moodHappy = "non_happy";        // TaggingWorker l'a déjà écouté, sans humeur nette
        assertEquals(false, EssentiaClient.needsListening(analysed, null));

        TagInfo withMood = new TagInfo();
        withMood.mood = "Romantic";              // trouvée par MusicBrainz/Discogs
        assertEquals(false, EssentiaClient.needsListening(withMood, null));

        TagInfo diskHasMood = new TagInfo();
        diskHasMood.mood = "Sad";                // sur le fichier, pas encore dans le résultat
        assertEquals(false, EssentiaClient.needsListening(empty, diskHasMood));
    }
}
