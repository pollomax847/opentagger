package com.opentagger.ui;

import static org.junit.Assert.assertArrayEquals;

import java.io.File;
import org.junit.Test;

/** Nom de fichier « Artiste - Titre » : un tiret entre parenthèses fait partie du titre (vu le 2026-12-06). */
public class ParseFilenameDashTest {

    private static String[] parse(String name) {
        return TaggingWorker.parseFilename(new File(name));
    }

    @Test public void aDashInsideParenthesesStaysInTheTitle() {
        assertArrayEquals(new String[]{"Ben Liebrand",
                        "In The Mix (Sat. 22-08-2020) (Special Grandmix Part 3 - Earth, Wind & Fire And Friends)"},
                parse("33. Ben Liebrand - In The Mix (Sat. 22-08-2020) (Special Grandmix Part 3 - Earth, Wind & Fire And Friends).mp3"));
    }

    @Test public void aCompilationNameBetweenArtistAndTitleIsStillDropped() {
        assertArrayEquals(new String[]{"Lynda", "Beau Parleur"}, parse("Lynda - 100 Hits Summer 2024 - Beau Parleur.mp3"));
        assertArrayEquals(new String[]{"SANTI", "Todo De Ti"}, parse("SANTI - Todo De Ti - Todo De Ti.mp3"));
    }

    @Test public void aHyphenInsideParenthesesIsNeverTheArtistTitleSeparator() {
        org.junit.Assert.assertEquals(-1, TaggingWorker.topLevelChar("Friday (8-Bit Riton, Nightcrawlers) (2021)", '-'));
        org.junit.Assert.assertEquals(-1, TaggingWorker.topLevelDash("Problèmes D'Amour (Ah Ou Ah version - bootleg) (0001)"));
        org.junit.Assert.assertEquals(11, TaggingWorker.topLevelChar("Bob Sinclar-Give A Lil Love", '-'));
    }
}
