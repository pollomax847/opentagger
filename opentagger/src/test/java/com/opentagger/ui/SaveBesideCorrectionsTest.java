package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import java.io.File;
import org.junit.Test;

/** « Enregistrer tout » n'attend plus la fin d'une longue passe de corrections automatiques (2026-12-17). */
public class SaveBesideCorrectionsTest {

    private static boolean conflict(WorkerHub.TaskKind a, WorkerHub.TaskKind b) {
        return WorkerHub.conflictsWithForTests(a, b) || WorkerHub.conflictsWithForTests(b, a);
    }

    @Test public void saveRunsBesideCorrectionsButNeverTwoOfTheSameKind() {
        assertFalse(conflict(WorkerHub.TaskKind.SAVE, WorkerHub.TaskKind.LIBRARY_FIX));
        assertTrue(conflict(WorkerHub.TaskKind.SAVE, WorkerHub.TaskKind.SAVE));
        assertTrue(conflict(WorkerHub.TaskKind.LIBRARY_FIX, WorkerHub.TaskKind.LIBRARY_FIX));
        // Les autres passes qui écrivent restent exclues des deux côtés.
        assertTrue(conflict(WorkerHub.TaskKind.LIBRARY_FIX, WorkerHub.TaskKind.UNDO_SAVE));
        assertTrue(conflict(WorkerHub.TaskKind.SAVE, WorkerHub.TaskKind.TRANSCODE));
    }

    @Test public void imageFixesLeaveFilesThatAreAboutToBeSavedOrBeingTagged() {
        FileEntry e = new FileEntry(new File("/m/a.mp3"), new TagInfo());
        e.status = FileEntry.Status.IDENTIFIED;
        assertTrue(CorrectionsPanel.awaitsSave(e));
        e.status = FileEntry.Status.PROCESSING;
        assertTrue(CorrectionsPanel.awaitsSave(e));
        e.status = FileEntry.Status.TAGGED;
        assertFalse(CorrectionsPanel.awaitsSave(e));
        e.status = FileEntry.Status.SKIPPED;
        assertFalse(CorrectionsPanel.awaitsSave(e));
    }
}
