package com.opentagger.ui;

import static org.junit.Assert.assertEquals;

import com.opentagger.MusicBrainzClient.ReleaseTrack;
import com.opentagger.MusicBrainzClient.ReleaseTracklist;
import com.opentagger.model.TagInfo;
import java.util.List;
import org.junit.Test;

/** Changer d'édition ne garde rien de l'ancienne (code-barres, Discogs, type « single »…) — 2026-12-15. */
public class MoveToEditionTest {

    private static TagInfo onTheSingle() {
        TagInfo t = new TagInfo();
        t.title = "High Hopes"; t.artist = "Bruce Springsteen";
        t.album = "High Hopes"; t.releaseMbid = "single"; t.releaseGroupMbid = "rg-single";
        t.track = "1"; t.trackTotal = "1"; t.barcode = "0888430000000"; t.label = "Columbia"; t.catalogNo = "SINGLE-1";
        t.discogsId = "123"; t.discogsMasterId = "456"; t.releaseDiscogsUrl = "https://www.discogs.com/release/123";
        t.releaseType = "single"; t.isLive = "1"; t.date = "2013-11-03"; t.media = "Digital Media"; t.country = "XW";
        return t;
    }

    private static ReleaseTracklist album(String rg) {
        List<ReleaseTrack> tracks = List.of(
                new ReleaseTrack(1, 1, 12, "High Hopes", "Bruce Springsteen", "rec-1", 172000, "", "trk-1", ""),
                new ReleaseTrack(1, 2, 12, "Harry's Place", "Bruce Springsteen", "rec-2", 209000, "", "trk-2", ""));
        return new ReleaseTracklist("br", "High Hopes", "Bruce Springsteen", "Springsteen, Bruce", "2014", rg, false, tracks,
                "BR", "", "Official", "Sony", "88843", "Latn", "70248960-cb53-4ea4-943a-edb18f7d336f", "album", "2014", null);
    }

    @Test public void fromTheSingleToTheAlbumNothingOfTheSingleRemains() {
        TagInfo t = onTheSingle();
        ReleaseTracklist tl = album("rg-album");
        TaggingWorker.moveToEdition(t, tl, tl.tracks().get(0));
        assertEquals("br", t.releaseMbid);
        assertEquals("rg-album", t.releaseGroupMbid);
        assertEquals("trk-1", t.releaseTrackMbid);
        assertEquals("1", t.track);
        assertEquals("12", t.trackTotal);
        assertEquals("", t.barcode);
        assertEquals("Sony", t.label);
        assertEquals("88843", t.catalogNo);
        assertEquals("", t.discogsId);
        assertEquals("", t.discogsMasterId);
        assertEquals("", t.releaseDiscogsUrl);
        assertEquals("album", t.releaseType);
        assertEquals("0", t.isLive);
        assertEquals("BR", t.country);
        assertEquals("70248960-cb53-4ea4-943a-edb18f7d336f", t.albumArtistMbid);
        assertEquals("High Hopes", t.title);
    }

    @Test public void anotherEditionOfTheSameAlbumKeepsWhatDescribesTheAlbum() {
        TagInfo t = onTheSingle();
        t.releaseGroupMbid = "rg-album"; t.releaseType = "album;live"; t.discogsMasterId = "456";
        ReleaseTracklist tl = album("rg-album");
        TaggingWorker.moveToEdition(t, tl, tl.tracks().get(1));
        assertEquals("456", t.discogsMasterId);
        assertEquals("1", t.isLive);
        assertEquals("", t.discogsId);   // propre à l'ancienne édition
        assertEquals("2", t.track);
    }
}
