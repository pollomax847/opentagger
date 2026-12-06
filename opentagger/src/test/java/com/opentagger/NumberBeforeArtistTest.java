package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.opentagger.model.TagInfo;
import java.nio.file.Path;
import org.junit.Test;

/** Pas de numéro devant le nom d'un artiste (demande de l'utilisateur, 2026-12-06) ; les vrais noms à chiffres restent. */
public class NumberBeforeArtistTest {

    private static TagInfo tags(String artist, String albumArtist, String album, String title) {
        TagInfo t = new TagInfo();
        t.artist = artist; t.albumArtist = albumArtist; t.album = album; t.title = title;
        return t;
    }

    private static TagInfo fromName(String fileName, TagInfo t) {
        new LocalCorrector().extractFromFilenameIfEmpty(t, Path.of("/x", fileName));
        LocalCorrector.removeNumberBeforeArtist(t);
        return t;
    }

    @Test public void aTrackNumberInTheFileNameIsNotTheArtist() {
        // « 09 - working.mp3 », sans tag d'artiste : vu le 2026-12-06, crédité « 09 »
        TagInfo t = fromName("09 - working.mp3", tags("", "", "Now That's What I Call Music! 80", "Working"));
        assertEquals("", t.artist);
        assertEquals("09", t.track);
        TagInfo u = fromName("16 - The Group Who Couldn't Say.mp3", tags("", "Grandaddy", "Save Stereogum", ""));
        assertEquals("", u.artist);   // pas « 16 » ; l'artiste de l'album n'est pas sûr (« The Primitives » pour Tate McRae)
        assertEquals("The Group Who Couldn't Say", u.title);
    }

    @Test public void aTrackNumberLeftInTheArtistTagIsCleared() {
        TagInfo t = tags("09", "The Primitives", "Now That's What I Call Music! 80", "Working");
        LocalCorrector.removeNumberBeforeArtist(t);
        assertEquals("", t.artist);
    }

    @Test public void aGroupNamedWithDigitsIsStillTakenFromTheFileName() {
        TagInfo t = fromName("113 - Banlieue.mp3", tags("", "", "", ""));
        assertEquals("113", t.artist);
        assertEquals("Banlieue", t.title);
        TagInfo w = fromName("1-01 - Wale - Bad.mp3", tags("", "", "", ""));
        assertEquals("Wale", w.artist);
        assertEquals("Bad", w.title);
        assertEquals("01", w.track);
        TagInfo g = fromName("54-40 - Ocean Pearl.mp3", tags("", "", "", ""));
        assertEquals("54-40", g.artist);
        TagInfo d = fromName("1-07 - Ocean Pearl.mp3", tags("", "", "", ""));
        assertEquals("", d.artist);
        assertEquals("07", d.track);
        TagInfo u = fromName("01 - 113 - Au summum.mp3", tags("", "", "", ""));
        assertEquals("113", u.artist);
        assertEquals("Au Summum", u.title);
    }

    @Test public void aListNumberIsRemoved() {
        TagInfo t = tags("2579. Atlas Touch", "2579. Atlas Touch", "", "Atlas: Touch");
        LocalCorrector.removeNumberBeforeArtist(t);
        assertEquals("Atlas Touch", t.artist);
        assertEquals("Atlas Touch", t.albumArtist);
        TagInfo u = fromName("0047. Jean Schultheis - Confidence pour confidence.mp3", tags("", "", "", ""));
        assertEquals("Jean Schultheis", u.artist);
        TagInfo fuzzy = tags("2573. Eddy Gross", "2573. Eddy Gross", "", "Duhkha");
        fuzzy.artistMbid = "5cd668b6-0000-0000-0000-000000000000";
        LocalCorrector.removeNumberBeforeArtist(fuzzy);
        assertEquals("Eddy Gross", fuzzy.artist);
    }

    @Test public void anArtistThatIsReallyTheAlbumNameTakesTheAlbumArtist() {
        TagInfo t = tags("1964 - Olympia 64", "Johnny Hallyday", "1964 - Olympia 64", "Les Guitares Jouent");
        LocalCorrector.removeNumberBeforeArtist(t);
        assertEquals("Johnny Hallyday", t.artist);
    }

    @Test public void realNamesWithDigitsAndMusicBrainzArtistsAreLeftAlone() {
        for (String name : new String[] {"113", "2Pac", "50 Cent", "13 Organisé", "10.kret", "1, 2, 3, Soleils", "702", "54-40", "16-17"}) {
            TagInfo t = tags(name, "", "", "x");
            LocalCorrector.removeNumberBeforeArtist(t);
            assertEquals(name, t.artist);
        }
        TagInfo mb = tags("16", "Grandaddy", "", "x");
        mb.artistMbid = "9a407ae8-afbb-4a3a-abb1-1fab4b3c26af";
        LocalCorrector.removeNumberBeforeArtist(mb);
        assertEquals("16", mb.artist);   // venu de MusicBrainz : jamais touché ici
    }
}
