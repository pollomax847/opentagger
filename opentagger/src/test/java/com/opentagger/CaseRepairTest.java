package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.junit.Test;

/** Réparation de la casse abîmée par l'ancienne capitalisation (2026-12-05) : seule la casse change, jamais le texte. */
public class CaseRepairTest {

    private static final Set<String> LOWER = Set.of("de", "le", "la", "les", "du", "des", "et", "ou", "à", "au", "aux",
            "the", "of", "and", "or", "in", "on", "at", "to", "vs");
    private static final Set<String> PREFIXES = Set.of("Mc", "Mac", "O'");

    @Test
    public void onlyTheCaseIsTaken() {
        assertEquals("Seek Bromance (Avicii Vocal Edit)",
                CaseRepair.transferCase("Seek Bromance (avicii Vocal Edit)", "Seek Bromance (Avicii Vocal Edit)"));
        assertEquals("Heavy on My Mind (radio mix)", CaseRepair.transferCase("Heavy on My Mind (radio Mix)", "Heavy on My Mind (radio mix)"));
        assertEquals("DJ Snake", CaseRepair.transferCase("Dj Snake", "DJ Snake"));
        // Apostrophe d'une autre forme : la casse vient de MusicBrainz, l'apostrophe actuelle reste.
        assertEquals("Dans les yeux d'Émilie", CaseRepair.transferCase("Dans les Yeux D'émilie", "Dans les yeux d’Émilie"));
    }

    @Test
    public void anyOtherDifferenceLeavesTheValueAlone() {
        assertNull(CaseRepair.transferCase("Enter Sandman", "Enter Sandman"));                   // rien à changer
        assertNull(CaseRepair.transferCase("Joe le Taxi", "Joe le taxi (live)"));                // autre texte
        assertNull(CaseRepair.transferCase("Bara Bara Bere Bere", "Bara Bara Bere Berf"));       // une lettre différente
        assertNull(CaseRepair.transferCase("Ruta", "Rúta"));                                     // accent, pas casse
    }

    @Test
    public void repairFromARelease() throws Exception {
        JsonNode rel = new ObjectMapper().readTree("""
            {"title":"Feedback","artist-credit":[{"name":"Janet Jackson","joinphrase":""}],
             "media":[{"tracks":[
               {"id":"t1","title":"Feedback (GHP Orgapella)","recording":{"id":"r1","title":"Feedback (GHP Orgapella)",
                 "artist-credit":[{"name":"Janet Jackson","joinphrase":" feat. "},{"name":"DJ Snake","joinphrase":""}]}},
               {"id":"t2","title":"Other","recording":{"id":"r2"}}]}]}""");
        CaseRepair.Fields cur = new CaseRepair.Fields("Feedback (ghp Orgapella)", "Janet Jackson Feat. Dj Snake", "Feedback", "Janet Jackson");
        CaseRepair.Fields fix = CaseRepair.repair(rel, "t1", "r1", cur);
        assertEquals("Feedback (GHP Orgapella)", fix.title());
        assertEquals("Janet Jackson feat. DJ Snake", fix.artist());
        assertNull(fix.album());          // déjà juste
        assertNull(fix.albumArtist());
        // Piste retrouvée par l'enregistrement si l'identifiant de piste manque.
        assertEquals("Feedback (GHP Orgapella)", CaseRepair.repair(rel, "", "r1", cur).title());
        // Piste absente de la parution : seul l'album peut être comparé.
        assertNull(CaseRepair.repair(rel, "x", "y", cur));
    }

    @Test
    public void onlyValuesShapedByTheOldCapitalizerAreCandidates() {
        assertTrue(CaseRepair.couldBeLegacyOutput("Seek Bromance (avicii Vocal Edit)", LOWER, PREFIXES));
        assertTrue(CaseRepair.couldBeLegacyOutput("Dj Snake", LOWER, PREFIXES));
        assertTrue(CaseRepair.couldBeLegacyOutput("Paul McCartney", LOWER, PREFIXES));
        assertFalse(CaseRepair.couldBeLegacyOutput("Heavy on My Mind (radio mix)", LOWER, PREFIXES));
        assertFalse(CaseRepair.couldBeLegacyOutput("DJ Snake", LOWER, PREFIXES));
        assertFalse(CaseRepair.couldBeLegacyOutput("Armand van Helden", LOWER, PREFIXES));
    }
}
