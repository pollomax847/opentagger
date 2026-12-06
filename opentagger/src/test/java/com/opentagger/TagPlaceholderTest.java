package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** « \N » (NULL d'un export de base de données) et « (null) » écrits dans un tag sont lus comme vides. */
public class TagPlaceholderTest {

    @Test public void nullMarkersAreEmpty() {
        assertTrue(TagReader.isPlaceholder("\\N"));
        assertTrue(TagReader.isPlaceholder(" \\N "));
        assertTrue(TagReader.isPlaceholder("(null)"));
        assertFalse(TagReader.isPlaceholder("N"));
        assertFalse(TagReader.isPlaceholder("Null"));
        assertFalse(TagReader.isPlaceholder("Eddy Wata"));
    }

    @Test public void aCachedReadLosesThem() {
        TagInfo t = new TagInfo();
        t.artist = "\\N";
        t.albumArtist = "\\N";
        t.title = "IN YOUR MIND";
        TagReader.dropPlaceholders(t);
        assertEquals("", t.artist);
        assertEquals("", t.albumArtist);
        assertEquals("IN YOUR MIND", t.title);
    }
}
