package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ContradictsInputTest {

    @Test
    public void unrelatedCandidateContradictsFilename() {
        assertTrue(TaggingWorker.contradictsInput("Drake", "Summer Sixteen", "", "",
                "T. Rex", "Summer Deep"));
    }

    @Test
    public void sameArtistOrSameTitleIsNotAContradiction() {
        assertFalse(TaggingWorker.contradictsInput("Daft Punk", "One More Time", "", "",
                "Daft Punk", "One More Time"));
        assertFalse(TaggingWorker.contradictsInput("Daft Punk", "One More Time", "", "",
                "Daft Punk", "Harder Better Faster Stronger"));
        assertFalse(TaggingWorker.contradictsInput("Someone", "Havana", "", "",
                "Camila Cabello", "Havana"));
    }

    @Test
    public void nothingUsableMeansNoContradiction() {
        assertFalse(TaggingWorker.contradictsInput("", "", "", "", "Any", "Thing"));
        assertFalse(TaggingWorker.contradictsInput("Drake", "", "", "", "T. Rex", "Summer Deep"));
        assertFalse(TaggingWorker.contradictsInput("", "Track 7", "", "", "T. Rex", "Summer Deep"));
    }

    // ── Raccourci « MB texte rapide » : le nom du fichier contre ses tags ─────────────────────────

    @Test
    public void aFileNamedAfterAnotherSongThanItsTagsIsAContradiction() {
        // Vu en direct : « La Luna (radio version) (1999).mp3 » tagué « Florent Campana – Et Dieu Pour Tous ».
        assertTrue(TaggingWorker.filenameContradictsTags("", "La Luna (radio version) (1999)",
                "Florent Campana", "Et Dieu Pour Tous"));
        // « Various Artists - Fetenhits Fußball WM 2018 - 18 - Dschinghis Khan » tagué « Chaka Khan – Eye to Eye ».
        String[] fn = TaggingWorker.parseFilename(new java.io.File(
                "Various Artists - Fetenhits Fußball WM 2018 - 18 - Dschinghis Khan.mp3"));
        assertTrue(TaggingWorker.filenameContradictsTags(fn[0], fn[1], "Chaka Khan", "Eye to Eye"));
        // Bon titre, autre artiste.
        assertTrue(TaggingWorker.filenameContradictsTags("Chaddwick", "Beat for Egg Man", "Beastie Boys", "Beat for Egg Man"));
    }

    @Test
    public void aFileNamedLikeItsTagsIsNotAContradiction() {
        assertFalse(TaggingWorker.filenameContradictsTags("Daft Punk", "One More Time (Radio Edit)", "Daft Punk", "One More Time"));
        assertFalse(TaggingWorker.filenameContradictsTags("", "Méli-mélo", "Zaz", "Meli-Melo"));
        assertFalse(TaggingWorker.filenameContradictsTags("David Guetta feat. Sia", "Titanium", "David Guetta", "Titanium"));
        assertFalse(TaggingWorker.filenameContradictsTags("Beyonce", "Halo", "Beyoncé", "Halo"));
        String[] fn = TaggingWorker.parseFilename(new java.io.File("07 - The Beatles - Help!.mp3"));
        assertFalse(TaggingWorker.filenameContradictsTags(fn[0], fn[1], "The Beatles", "Help!"));
    }

    @Test
    public void aFileNameThatSaysNothingContradictsNothing() {
        assertFalse(TaggingWorker.filenameContradictsTags("", "Track 7", "Oasis", "Wonderwall"));
        assertFalse(TaggingWorker.filenameContradictsTags("", "", "Oasis", "Wonderwall"));
        assertFalse(TaggingWorker.filenameContradictsTags("Various Artists", "Wonderwall", "Oasis", "Wonderwall"));
    }
}
