package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.opentagger.MetadataCache;
import com.opentagger.MetadataCache.DecisionStamp;
import com.opentagger.model.FileEntry;
import com.opentagger.model.SkipReason;
import com.opentagger.model.TagInfo;
import com.opentagger.ui.MainFrame.StartupDecision;
import java.io.File;
import java.nio.file.Files;
import org.junit.Test;

/**
 * Décisions gardées d'une session à l'autre (2026-12-15, « cela bloque les audios et les nouvelles corrections ») : 15 673
 * ré-identifications pas encore enregistrées étaient jetées au démarrage parce que le fichier était déjà tagué, et les
 * décisions d'anciennes versions n'étaient jamais refaites.
 */
public class StartupDecisionTest {

    private static final long RULES = 1_000_000L;
    private static final long NOW = RULES + 5 * 86_400_000L;
    private static final long SIZE = 4_000_000, MTIME = 1_700_000_000_000L;

    private static DecisionStamp at(long ts) { return new DecisionStamp(SIZE, MTIME, ts); }

    private static StartupDecision decide(boolean tagged, DecisionStamp pending, DecisionStamp verdict) {
        return MainFrame.startupDecision(tagged, pending, verdict, SIZE, MTIME, RULES, NOW, true);
    }

    @Test public void aReidentificationOfATaggedFileIsOfferedAgainNotThrownAway() {
        assertEquals(StartupDecision.RESTORE, decide(true, at(RULES + 1), null));
        assertEquals(StartupDecision.RESTORE, decide(false, at(RULES + 1), null));
    }

    @Test public void decisionsOfAnOlderVersionAreRedone() {
        assertEquals("tagué : ré-identification forcée", StartupDecision.REDO, decide(true, at(RULES - 1), null));
        assertEquals("non tagué : simplement en attente", StartupDecision.NONE, decide(false, at(RULES - 1), null));
        assertEquals(StartupDecision.REDO, decide(true, null, at(RULES - 1)));
        assertEquals(StartupDecision.NONE, decide(false, null, at(RULES - 1)));
    }

    @Test public void currentVerdictsAreKeptForUntaggedFilesOnly() {
        assertEquals(StartupDecision.VERDICT, decide(false, null, at(RULES + 1)));
        assertEquals(StartupDecision.NONE, decide(true, null, at(RULES + 1)));
    }

    @Test public void aChangedFileOrAnExpiredVerdictMeansNothing() {
        assertEquals(StartupDecision.NONE, MainFrame.startupDecision(true, at(RULES + 1), null, SIZE + 1, MTIME, RULES, NOW, true));
        assertEquals(StartupDecision.NONE, MainFrame.startupDecision(false, null, at(RULES + 1), SIZE, MTIME + 1, RULES, NOW, true));
        long later = RULES + 40 * 86_400_000L;
        assertEquals(StartupDecision.NONE, MainFrame.startupDecision(false, null, at(RULES + 1), SIZE, MTIME, RULES, later, true));
    }

    private static StartupDecision stale(boolean tagged, DecisionStamp pending, DecisionStamp verdict) {
        return MainFrame.startupDecision(tagged, pending, verdict, SIZE, MTIME, RULES, NOW, false);
    }

    @Test public void aFileTaggedBeforeTheCurrentRulesIsReanalysedLikeSongKong() {
        assertEquals("MBID d'un autre logiciel ou ancienne version : réanalysé", StartupDecision.REDO, stale(true, null, null));
        assertEquals("pas tagué : simplement en attente", StartupDecision.NONE, stale(false, null, null));
        assertEquals("déjà réanalysé, en attente d'enregistrement", StartupDecision.RESTORE, stale(true, at(RULES + 1), null));
        assertEquals("réanalysé sans succès avec les règles actuelles : tags gardés, pas refait à chaque démarrage",
                StartupDecision.NONE, stale(true, null, at(RULES + 1)));
        assertEquals("enregistré avec les règles actuelles : reste tagué", StartupDecision.NONE, decide(true, null, null));
    }

    @Test public void theLatestDecisionWins() {
        assertEquals(StartupDecision.VERDICT, decide(false, at(RULES + 1), at(RULES + 2)));
        assertEquals(StartupDecision.RESTORE, decide(false, at(RULES + 3), at(RULES + 2)));
    }

    @Test public void stampsAreReadWithoutTheTags() {
        String p = "/tmp/ot-test/stamp.mp3";
        try (MetadataCache c = new MetadataCache()) {
            TagInfo t = new TagInfo();
            t.title = "Titre";
            c.savePendingIdentified(p, SIZE, MTIME, t);
            c.saveSkippedVerdict(p + "2", SIZE, MTIME, "LOW_SCORE", "score bas");
            DecisionStamp s = c.pendingStamps().get(p);
            assertNotNull("index couvrant présent, sinon la requête échoue", s);
            assertEquals(SIZE, s.size());
            assertEquals(MTIME, s.mtime());
            assertTrue(s.ts() > 0);
            assertNotNull(c.verdictStamps().get(p + "2"));
            c.recordFileTagging(p + "3", "mbid");
            assertTrue(c.identifiedSince(System.currentTimeMillis() - 60_000).contains(p + "3"));
            assertTrue(!c.identifiedSince(System.currentTimeMillis() + 60_000).contains(p + "3"));
            c.deletePendingIdentified(p);
        }
    }

    @Test public void aSkipForgetsTheIdentificationKeptForThisFile() throws Exception {
        File f = Files.createTempFile("ot-skip", ".mp3").toFile();
        try {
            Files.write(f.toPath(), new byte[1024]);
            try (MetadataCache c = new MetadataCache()) {
                c.savePendingIdentified(f.getAbsolutePath(), f.length(), f.lastModified(), new TagInfo());
            }
            FileEntry e = new FileEntry(f, new TagInfo());
            e.status = FileEntry.Status.SKIPPED;
            e.skipReason = SkipReason.LOW_SCORE;
            e.message = "score bas";
            TaggingWorker.rememberVerdict(e);
            try (MetadataCache c = new MetadataCache()) {
                assertNull(c.loadPendingIdentified(f.getAbsolutePath(), f.length(), f.lastModified()));
                assertNotNull(c.loadSkippedVerdict(f.getAbsolutePath(), f.length(), f.lastModified()));
            }
        } finally {
            Files.deleteIfExists(f.toPath());
        }
    }
}
