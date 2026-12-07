package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;
import java.util.List;
import org.junit.Test;

/** Deezer complète la Passe complète (2026-12-07) — réponses réelles de l'API, abrégées. */
public class DeezerInfoTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode json(String s) throws Exception { return M.readTree(s); }

    private static JsonNode hit(long id, String title, String artist, String album, int sec) throws Exception {
        return json("{\"id\": " + id + ", \"title\": \"" + title + "\", \"duration\": " + sec
                + ", \"artist\": {\"name\": \"" + artist + "\"}, \"album\": {\"id\": " + (id + 1) + ", \"title\": \"" + album + "\"}}");
    }

    private static TagInfo file(String artist, String title, String album) {
        TagInfo t = new TagInfo();
        t.artist = artist; t.title = title; t.album = album;
        return t;
    }

    private static final String TRACK = "{\"id\": 6297555, \"title\": \"Alors on danse (Radio Edit)\", \"isrc\": \"FRUM70902424\","
            + " \"duration\": 208, \"bpm\": 119.8, \"release_date\": \"2010-06-14\","
            + " \"artist\": {\"name\": \"Stromae\"}, \"album\": {\"id\": 576738, \"title\": \"Cheese\"}}";
    private static final String ALBUM = "{\"id\": 576738, \"title\": \"Cheese\", \"upc\": \"600753271605\","
            + " \"label\": \"Universal Music Distributed Labels\", \"release_date\": \"2010-06-14\", \"record_type\": \"album\","
            + " \"genres\": {\"data\": [{\"id\": 113, \"name\": \"Dance\"}, {\"id\": 132, \"name\": \"Pop\"}]}}";

    @Test public void theSameAlbumIsPreferredAndAnotherVersionLengthIsRefused() throws Exception {
        TagInfo ti = file("Stromae", "Alors on danse", "Cheese");
        JsonNode remix = hit(1, "Alors On Danse (feat. Stromae)", "Dubdogz", "Alors On Danse (feat. Stromae)", 168);
        JsonNode single = hit(7293958, "Alors On Danse", "Stromae", "Alors On Danse", 207);
        JsonNode cheese = hit(6297555, "Alors on danse (Radio Edit)", "Stromae", "Cheese", 208);
        JsonNode extended = hit(9, "Alors on danse (Extended Mix)", "Stromae", "Cheese", 290);
        assertSame(cheese, DeezerClient.pickTrack(List.of(remix, single, extended, cheese), ti, 209));
        // le fichier est la version longue : la radio edit de 208 s n'est pas la sienne
        assertSame(extended, DeezerClient.pickTrack(List.of(single, cheese, extended), ti, 291));
        // aucune version de cette durée
        assertNull(DeezerClient.pickTrack(List.of(single, cheese, extended), ti, 245));
        // durée inconnue : pas de recherche par le texte
        assertNull(DeezerClient.pickTrack(List.of(cheese), ti, 0));
    }

    @Test public void anotherSongWithASharedWordIsRefused() throws Exception {
        TagInfo ti = file("Taylor Swift", "Style", "1989");
        assertNull(DeezerClient.pickTrack(List.of(hit(1, "Thug Style", "2Pac", "R U Still Down?", 231)), ti, 231));
    }

    @Test public void onlyEmptyFieldsAreFilled() throws Exception {
        TagInfo ti = file("Stromae", "Alors on danse", "Cheese");
        ti.genre = "Electronic";
        List<String> filled = DeezerClient.fill(ti, json(TRACK), json(ALBUM));
        assertEquals("FRUM70902424", ti.isrc);
        assertEquals("120", ti.bpm);
        assertEquals("Universal Music Distributed Labels", ti.label);
        assertEquals("600753271605", ti.barcode);
        assertEquals("2010", ti.year);
        assertEquals("2010-06-14", ti.date);
        assertEquals("Electronic", ti.genre);
        assertEquals(List.of("isrc", "bpm", "label", "barcode", "year", "date"), filled);
    }

    @Test public void aDifferentYearIsNeverReplacedAndNoAlbumMeansNoAlbumFields() throws Exception {
        TagInfo ti = file("Stromae", "Alors on danse", "Cheese");
        ti.year = "2009";                     // le fichier dit 2009 : la date Deezer (2010) ne s'ajoute pas
        ti.bpm = "121";
        DeezerClient.fill(ti, json(TRACK), json(ALBUM));
        assertEquals("2009", ti.year);
        assertEquals("", ti.date);
        assertEquals("121", ti.bpm);

        TagInfo other = file("Stromae", "Alors on danse", "Hits 2010");
        List<String> filled = DeezerClient.fill(other, json(TRACK), null);
        assertEquals(List.of("isrc", "bpm"), filled);
        assertEquals("", other.label);
        assertEquals("", other.genre);
    }

    @Test public void genreComesFromTheAlbumWhenNothingElseHadOne() throws Exception {
        TagInfo ti = file("Stromae", "Alors on danse", "Cheese");
        DeezerClient.fill(ti, json(TRACK), json(ALBUM));
        assertEquals("Dance, Pop", ti.genre);
    }

    @Test public void albumNamesMustBeTheSameEdition() {
        assertEquals(true, DeezerClient.sameAlbum("Cheese", "cheese"));
        assertEquals(true, DeezerClient.sameAlbum("Racine Carrée", "Racine carree"));
        assertEquals(false, DeezerClient.sameAlbum("Cheese", "Cheese (Deluxe Edition)"));
        assertEquals(false, DeezerClient.sameAlbum("", "Cheese"));
    }

    @Test public void unknownDeezerValuesAreIgnored() throws Exception {
        TagInfo ti = file("Stromae", "Alors on danse", "Cheese");
        DeezerClient.fill(ti, json("{\"bpm\": 0, \"isrc\": \"\"}"),
                json("{\"upc\": \"\", \"release_date\": \"0000-00-00\", \"genres\": {\"data\": []}}"));
        assertEquals("", ti.bpm);
        assertEquals("", ti.isrc);
        assertEquals("", ti.barcode);
        assertEquals("", ti.year);
        assertEquals("", ti.genre);
    }
}
