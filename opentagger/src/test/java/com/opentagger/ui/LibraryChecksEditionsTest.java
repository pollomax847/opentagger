package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import com.opentagger.ui.LibraryChecks.Check;
import com.opentagger.ui.LibraryChecks.Field;
import com.opentagger.ui.LibraryChecks.Fix;
import com.opentagger.ui.LibraryChecks.Track;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** « À corriger » : album en plusieurs éditions, identifiants mal écrits (2026-12-15). */
public class LibraryChecksEditionsTest {

    private final List<Track<String>> tracks = new ArrayList<>();

    private TagInfo add(String path, String title, String album, String release) {
        TagInfo t = new TagInfo();
        t.artist = "Bruce Springsteen"; t.albumArtist = "Bruce Springsteen"; t.title = title; t.album = album;
        t.year = "2014"; t.genre = "Rock"; t.track = String.valueOf(tracks.size() + 1); t.replayGainTrackGain = "-5.00 dB";
        t.releaseMbid = release;
        tracks.add(new Track<>(path, Paths.get(path), t, false));
        return t;
    }

    @Test public void anAlbumWhoseTracksPointToSeveralEditionsIsReported() {
        add("/m/BS/High Hopes/01.mp3", "High Hopes", "High Hopes", "single");
        add("/m/BS/High Hopes/02.mp3", "Harry's Place", "High Hopes", "br");
        add("/m/BS/High Hopes/03.mp3", "American Skin", "High Hopes", "BR");   // même édition, autre casse
        add("/m/BS/High Hopes/09.mp3", "Hunter of Invisible Game", "High Hopes", "ca");
        add("/m/BS/Other/01.mp3", "A", "Other", "x");
        add("/m/BS/Other/02.mp3", "B", "Other", "X");
        var r = LibraryChecks.analyze(tracks, "Various Artists");
        assertEquals(4, r.found(Check.MIXED_EDITIONS).size());
        assertEquals(1, r.mixedEditions().size());
        assertEquals(4, r.mixedEditions().get(0).size());
    }

    @Test public void capitalisedIdentifiersGetAFix() {
        TagInfo t = add("/m/BS/High Hopes/01.mp3", "High Hopes", "High Hopes", "Ae605918-508e-4efc-9e71-Bd61833be205");
        t.isrc = "Ussm11306944";
        t.country = "Br";
        add("/m/BS/High Hopes/02.mp3", "Harry's Place", "High Hopes", "ae605918-508e-4efc-9e71-bd61833be205");
        var r = LibraryChecks.analyze(tracks, "Various Artists");
        assertEquals(List.of("/m/BS/High Hopes/01.mp3"), r.found(Check.ID_CASE));
        Map<Field, String> fix = null;
        for (Fix<String> f : r.fixes(Check.ID_CASE)) if (f.ref().equals("/m/BS/High Hopes/01.mp3")) fix = f.changes();
        assertEquals("ae605918-508e-4efc-9e71-bd61833be205", fix.get(Field.RELEASE_MBID));
        assertEquals("USSM11306944", fix.get(Field.ISRC));
        assertEquals("BR", fix.get(Field.COUNTRY));
        assertEquals("BR", fix.get(Field.RELEASE_COUNTRY));
        assertTrue("même édition malgré la casse", r.found(Check.MIXED_EDITIONS).isEmpty());
        for (Map.Entry<Field, String> e : fix.entrySet()) {   // chaque champ sait se relire et s'écrire dans TagInfo
            TagInfo copy = t.copy();
            e.getKey().set(copy, e.getValue());
            assertEquals(e.getValue(), e.getKey().get(copy));
        }
    }
}
