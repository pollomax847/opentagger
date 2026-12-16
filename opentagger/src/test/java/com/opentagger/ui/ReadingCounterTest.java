package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import java.io.File;
import org.junit.Test;

/** Après un redémarrage, un fichier dont le scan n'a pas encore lu les tags n'est pas « En attente » (2026-12-16). */
public class ReadingCounterTest {

    @Test
    public void aFileNotReadYetIsCountedAsReadingNotPending() {
        FileEntry e = new FileEntry(new File("/tmp/ot-test/a.flac"), new TagInfo());
        e.awaitingScan = true;
        assertTrue(MainFrame.isReading(e));

        e.awaitingScan = false;          // tags lus : statut réel
        assertFalse(MainFrame.isReading(e));

        e.awaitingScan = true;           // un statut déjà décidé l'emporte toujours
        e.status = FileEntry.Status.IDENTIFIED;
        assertFalse(MainFrame.isReading(e));
    }
}
