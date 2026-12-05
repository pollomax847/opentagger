package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Complétion : un enregistrement MusicBrainz qui ne dure pas comme le fichier n'est pas le sien (cas réel du 2026-12-05). */
public class CompleterLengthGuardTest {

    @Test public void aMinuteLongInterviewIsNotATwentyFiveMinuteVideo() {
        assertTrue(InfoCompleterWorker.lengthContradicts(1535, 62));
    }

    @Test public void editsAndExtendedMixesAreOtherRecordings() {
        assertTrue(InfoCompleterWorker.lengthContradicts(360, 210));
    }

    @Test public void smallGapsAndUnknownLengthsContradictNothing() {
        assertFalse(InfoCompleterWorker.lengthContradicts(241, 238));
        assertFalse(InfoCompleterWorker.lengthContradicts(240, 290));   // < 1 min
        assertFalse(InfoCompleterWorker.lengthContradicts(0, 62));
        assertFalse(InfoCompleterWorker.lengthContradicts(1535, 0));
    }
}
