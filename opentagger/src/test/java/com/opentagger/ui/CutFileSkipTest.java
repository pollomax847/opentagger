package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.SkipReason;
import java.io.File;
import org.junit.Test;

public class CutFileSkipTest {

    @Test
    public void aCutFileIsSkippedInPlaceAsUnreadable() {
        File f = new File("/tmp/slskd_incomplete/07 - Love Strikes.flac");
        FileEntry e = new FileEntry(f, new com.opentagger.model.TagInfo());
        TaggingWorker.markCut(e, f, 53, 244);
        assertEquals(FileEntry.Status.SKIPPED, e.status);
        assertEquals("verdict durable : pas refait à chaque démarrage", SkipReason.UNREADABLE, e.skipReason);
        assertTrue("jamais déplacé : le téléchargement peut encore se terminer", e.keepInPlaceIfSkipped);
        assertTrue(e.message, e.message.contains("0:53") && e.message.contains("4:04"));
    }
}
