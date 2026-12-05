package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** Films et séries hors du repli « mix » ; un fichier sans artiste n'est pas tagué (2026-12-05, dossier « _A vérifier »). */
public class LongFormatAndTaggedTest {

    @Test
    public void filmAndSeriesNamesAreRecognised() {
        assertTrue(TaggingWorker.looksLikeVideoRip("Happy.Gilmore.2.2025.1080p.NF.WEB-DL.DDP5.1.H.264-EniaHD.mp3"));
        assertTrue(TaggingWorker.looksLikeVideoRip("Mystery_Science_Theater_3000__1988__-_S06E01_-_Girls_Town.mp3"));
        assertTrue(TaggingWorker.looksLikeVideoRip("00 - Various Artists - La.planete.des.singes.suprematie--SCREENER-www.lien-torrent.com.mp3"));
        assertTrue(TaggingWorker.looksLikeVideoRip("Light___Magic_1x04_He_encontrado_a_mi_gente_2022_Lucasfilm_HDTVrip_h264_1080p_AAC_2ch_spa.mp3"));
    }

    @Test
    public void mixAndSongNamesAreNot() {
        assertFalse(TaggingWorker.looksLikeVideoRip("Frantz Dfk - Funky Disco mix Sessions by Frantz Dfk - 00 - Episode 16 Saison 5.mp3"));
        assertFalse(TaggingWorker.looksLikeVideoRip("00 - Bbc Radio 1 - Essential Mix - 2004-04-04 - Armand Van Helden.mp3"));
        assertFalse(TaggingWorker.looksLikeVideoRip("Dj Snake Ultra Mix 2015 (2).mp3"));
        assertFalse(TaggingWorker.looksLikeVideoRip("Massive Attack - 100th Window - 07 - Small Time Shot Away.mp3"));
        assertFalse(TaggingWorker.looksLikeVideoRip("Blink-182 - Enema of the State - 08 - Adam's Song.mp3"));
        assertFalse(TaggingWorker.looksLikeVideoRip("Area 51 - 1080 Degrees.mp3"));
    }

    @Test
    public void aFileWithoutArtistIsNotTagged() {
        TagInfo t = new TagInfo();
        t.title = "working"; t.taggedDate = "2026-09-28"; t.recordingMbid = "x";
        assertFalse(MainFrame.alreadyTagged(t, true));
        t.artist = "Tate McRae & Khalid";
        assertTrue(MainFrame.alreadyTagged(t, false));
        TagInfo plain = new TagInfo();
        plain.artist = "A"; plain.title = "B";
        assertFalse(MainFrame.alreadyTagged(plain, false));
        assertTrue(MainFrame.alreadyTagged(plain, true));
    }
}
