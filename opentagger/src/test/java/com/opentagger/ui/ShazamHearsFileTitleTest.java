package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** AcoustID entend un autre morceau, Shazam entend le titre du fichier sous un autre artiste : deux avis contre un. */
public class ShazamHearsFileTitleTest {

    @Test public void theSingerOrACoverStillHearsTheFilesSong() {
        assertTrue(TaggingWorker.shazamHearsFileTitle("Street Life", "", "Street Life (Edit)"));
        assertTrue(TaggingWorker.shazamHearsFileTitle("", "Scatman (Ski Ba Bop Ba Dop Bop)", "Scatman (Ski-Ba-Bop-Ba-Dop-Bop)"));
    }

    @Test public void anotherTitleOrAGenericOneDoesNot() {
        assertFalse(TaggingWorker.shazamHearsFileTitle("Street Life", "", "My Life"));
        assertFalse(TaggingWorker.shazamHearsFileTitle("Track 03", "", "Track 03"));
        assertFalse(TaggingWorker.shazamHearsFileTitle("Intro", "", "Intro"));
        assertFalse(TaggingWorker.shazamHearsFileTitle("Street Life", "", ""));
    }
}
