package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.opentagger.model.TagInfo;
import java.util.List;
import org.junit.Test;

/** Étiquettes envoyées à MusicBrainz : « Pop;Rock » partait comme UNE étiquette (2026-12-09). */
public class MbTagNamesTest {

    private static TagInfo tags(String genre, String mood) {
        TagInfo t = new TagInfo();
        t.genre = genre; t.mood = mood;
        return t;
    }

    @Test public void semicolonSeparatedGenresBecomeSeparateTags() {
        assertEquals(List.of("Pop", "Rock", "Happy"), TagEnrichment.mbTagNames(tags("Pop;Rock", "Happy")));
        assertEquals(List.of("Jazz", "Swing", "Traditional Pop", "Relaxed"),
                TagEnrichment.mbTagNames(tags("Jazz;Swing;Traditional Pop", "Relaxed")));
    }

    @Test public void theDiscogsFolkWorldAndCountryGenreLosesItsAmpersand() {
        assertEquals(List.of("Folk", "World", "Country"), TagEnrichment.mbTagNames(tags("Folk, World, & Country", "")));
    }

    @Test public void ampersandsInsideANameAndDuplicatesAreHandled() {
        assertEquals(List.of("Rock & Roll", "country"), TagEnrichment.mbTagNames(tags("Rock & Roll; country, Country", "")));   // la première écriture reste (MusicBrainz met tout en minuscules)
        assertEquals(List.of("Drum and Bass"), TagEnrichment.mbTagNames(tags("Drum and Bass", "")));
        assertEquals(List.of("Party"), TagEnrichment.mbTagNames(tags("", "Party")));
        assertEquals(List.of(), TagEnrichment.mbTagNames(tags(" ; ", "")));
    }
}
