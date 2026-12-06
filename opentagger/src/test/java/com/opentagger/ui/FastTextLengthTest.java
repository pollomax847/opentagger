package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Le raccourci « MB texte rapide » n'est pris que si la durée de l'enregistrement trouvé est celle du fichier. */
public class FastTextLengthTest {

    @Test public void aMuchLongerFileIsNotTakenOnItsTags() {
        assertTrue(TaggingWorker.fastTextLengthDisagrees(292, 238));    // « La plaine » de De Palmas, 2026-12-06
        assertTrue(TaggingWorker.fastTextLengthDisagrees(180, 240));
    }

    @Test public void aFewSecondsApartIsTheSameRecording() {
        assertFalse(TaggingWorker.fastTextLengthDisagrees(248, 245));
        assertFalse(TaggingWorker.fastTextLengthDisagrees(255, 240));   // 15 s : encore la même
        assertFalse(TaggingWorker.fastTextLengthDisagrees(615, 580));   // long morceau : 7 % de 580 = 40 s
    }

    @Test public void anUnknownLengthDoesNotStopTheShortcut() {
        assertFalse(TaggingWorker.fastTextLengthDisagrees(0, 238));
        assertFalse(TaggingWorker.fastTextLengthDisagrees(292, 0));
    }
}
