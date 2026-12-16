package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.SkipReason;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Repli « tags existants » (score 50) : pas une identification, rien d'écrit ni de déplacé (2026-12-16). */
public class KeptUnverifiedTest {

    private static FileEntry entry(int durationSec) {
        TagInfo cur = new TagInfo();
        cur.artist = "Anggun and Les Voix de L'espoir";
        cur.title = "Que Serai Je Demain?";
        cur.durationSec = durationSec;
        return new FileEntry(new File("/tmp/ot-test/00 Anggun.mp3"), cur);
    }

    @Test
    public void nothingFoundIsNotIdentifiedAndStaysInPlace() {
        FileEntry e = entry(215);
        TagInfo kept = new TagInfo();
        kept.artist = e.current.artist;
        kept.title = e.current.title;
        kept.score = 50;
        TaggingWorker.markKeptUnverified(e, new ArrayList<>(List.of(kept)));
        assertEquals(FileEntry.Status.SKIPPED, e.status);
        assertEquals("verdict durable, pas refait à chaque démarrage", SkipReason.NOT_IDENTIFIED, e.skipReason);
        assertTrue("jamais déplacé vers Sans_correspondance", e.keepInPlaceIfSkipped);
        assertTrue("proposition gardée en suggestion", e.candidates.contains(kept));
        assertTrue(e.message, e.message.contains("tags du fichier gardés"));
    }

    @Test
    public void aLongFormatSaysSo() {
        FileEntry e = entry(2803);
        TaggingWorker.markKeptUnverified(e, new ArrayList<>());
        assertTrue(e.message, e.message.startsWith("Format long (46 min)"));
    }
}
