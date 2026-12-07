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
}
