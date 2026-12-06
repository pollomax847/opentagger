package com.opentagger.ui;

import static org.junit.Assert.assertEquals;

import com.opentagger.model.TagInfo;
import java.util.List;
import org.junit.Test;

/** Une recherche par le titre seul n'identifie jamais un fichier automatiquement, sauf si l'album concorde. */
public class TitleOnlyCapTest {

    private static TagInfo rec(String artist, String title, String album, int score) {
        TagInfo t = new TagInfo();
        t.artist = artist;
        t.title = title;
        t.album = album;
        t.score = score;
        return t;
    }

    @Test public void aTitleAloneGoesToReview() {
        List<TagInfo> out = TaggingWorker.capTitleOnly(List.of(
                rec("BloodKin & William Tonks", "I Get Lonely", "2007-06-04: Red Light Cafe, Athens, GA, USA", 100),
                rec("Janet Jackson", "I Get Lonely", "The Velvet Rope", 100)), "");
        assertEquals(50, out.get(0).score);
        assertEquals(50, out.get(1).score);
    }

    @Test public void theAlbumConfirmsTheTitle() {
        List<TagInfo> out = TaggingWorker.capTitleOnly(List.of(
                rec("BloodKin & William Tonks", "I Get Lonely", "2007-06-04: Red Light Cafe, Athens, GA, USA", 100),
                rec("Janet Jackson", "I Get Lonely", "The Velvet Rope", 98)), "The Velvet Rope");
        assertEquals("Janet Jackson", out.get(0).artist);
        assertEquals(98, out.get(0).score);
        assertEquals(50, out.get(1).score);
    }

    @Test public void lowScoresStayAsTheyAre() {
        assertEquals(30, TaggingWorker.capTitleOnly(List.of(rec("X", "Y", "", 30)), "").get(0).score);
    }
}
