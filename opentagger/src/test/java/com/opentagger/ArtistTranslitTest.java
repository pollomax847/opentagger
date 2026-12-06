package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;
import java.util.Map;
import org.junit.Test;

/** Noms d'artistes en écriture latine (option « translittérer les artistes ») — données réelles de MusicBrainz, 2026-12-06. */
public class ArtistTranslitTest {

    private static String latin(String json) throws Exception {
        return MusicBrainzClient.latinNameOf(new ObjectMapper().readTree(json), new String[] {"en"});
    }

    @Test public void thePrimaryEnglishAliasWins() throws Exception {
        assertEquals("Akina Nakamori", latin("{\"name\":\"中森明菜\",\"sort-name\":\"Nakamori, Akina\",\"aliases\":["
                + "{\"name\":\"Nakamori Akina\",\"locale\":null,\"type\":null},"
                + "{\"name\":\"中森 明菜\",\"locale\":\"ja_JP\",\"primary\":true,\"type\":\"Artist name\"},"
                + "{\"name\":\"Akina Nakamori\",\"locale\":\"en\",\"primary\":true,\"type\":\"Artist name\"}]}"));
    }

    @Test public void withoutAnyLatinAliasTheSortNameIsTurnedAround() throws Exception {
        assertEquals("Yilin Cai", latin("{\"name\":\"蔡依林\",\"sort-name\":\"Cai, Yilin\",\"aliases\":[]}"));
        assertEquals("Okean Elzy", latin("{\"name\":\"Океан Ельзи\",\"sort-name\":\"Okean Elzy\"}"));
    }

    @Test public void aNameWithNoLatinFormAtAllStaysAsItIs() throws Exception {
        assertEquals("", latin("{\"name\":\"␍◥☳ ⏨⍳⏨⎹\",\"sort-name\":\"␍◥☳ ⏨⍳⏨⎹\",\"aliases\":[]}"));
        assertEquals("", latin("{\"name\":\"배인숙\",\"sort-name\":\"배인숙\"}"));
    }

    @Test public void theAlbumArtistIsTranslatedToo() {
        TagInfo t = new TagInfo();
        t.artist = "周杰倫"; t.artistMbid = "jay"; t.artistSort = "Chou, Jay";
        t.albumArtist = "周杰倫";                               // sans identifiant propre : le même artiste
        TagEnrichment.translateWith(t, Map.of("jay", "Jay Chou")::get);
        assertEquals("Jay Chou", t.artist);
        assertEquals("Jay Chou", t.albumArtist);
        assertEquals("Chou, Jay", t.artistSort);               // déjà latin : gardé
        TagInfo u = new TagInfo();
        u.artist = "Despina Vandi"; u.artistMbid = "dv";
        u.albumArtist = "Δέσποινα Βανδή"; u.albumArtistMbid = "dv";
        TagEnrichment.translateWith(u, Map.of("dv", "Despina Vandi")::get);
        assertEquals("Despina Vandi", u.albumArtist);
    }

    @Test public void aCreditOfSeveralArtistsIsLeftWhole() {
        TagInfo t = new TagInfo();
        t.artist = "西住みほ(cv.渕上舞) & 島田愛里寿(cv.竹達彩奈)"; t.artistMbid = "miho";
        t.albumArtist = "西住みほ";
        TagEnrichment.translateWith(t, Map.of("miho", "Miho Nishizumi")::get);
        assertEquals("西住みほ(cv.渕上舞) & 島田愛里寿(cv.竹達彩奈)", t.artist);
        assertEquals("西住みほ", t.albumArtist);               // pas son propre identifiant, et pas le même nom que l'artiste
        assertEquals(false, TagEnrichment.severalArtists("Борис Гребенщиков"));
        assertEquals(false, TagEnrichment.severalArtists("中森明菜"));
        assertEquals(true, TagEnrichment.severalArtists("Джаро & Ханза"));
        assertEquals(true, TagEnrichment.severalArtists("MEDUZA х Becky Hill х Goodboys"));   // х cyrillique
    }

    @Test public void anUnansweredLookupChangesNothing() {
        TagInfo t = new TagInfo();
        t.artist = "中森明菜"; t.artistMbid = "akina"; t.albumArtist = "中森明菜";
        TagEnrichment.translateWith(t, id -> null);
        assertEquals("中森明菜", t.artist);
        assertEquals("中森明菜", t.albumArtist);
    }
}
