package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

/** Recherche d'artiste MusicBrainz : la note ne suffit pas, il faut le même nom (cas réel du 2026-12-05). */
public class ArtistIdNamedTest {

    private static JsonNode json(String s) throws Exception { return new ObjectMapper().readTree(s); }

    @Test public void aHighScoreForAnotherNameIsRefused() throws Exception {
        JsonNode artists = json("[{\"id\":\"926be214\",\"name\":\"Moi-Même\",\"score\":86}]");
        assertEquals("", MusicBrainzClient.artistIdNamed(artists, "La Meilleure Version de Moi-Meme"));
    }

    @Test public void theSameNameOrAnAliasIsAccepted() throws Exception {
        JsonNode artists = json("[{\"id\":\"a\",\"name\":\"Other\",\"score\":100},"
                + "{\"id\":\"b\",\"name\":\"Alex Dias\",\"score\":95},"
                + "{\"id\":\"c\",\"name\":\"Ke$ha\",\"score\":90,\"aliases\":[{\"name\":\"Kesha\"}]}]");
        assertEquals("b", MusicBrainzClient.artistIdNamed(artists, "alex dias"));
        assertEquals("c", MusicBrainzClient.artistIdNamed(artists, "Kesha"));
    }

    @Test public void aLowScoreIsStillRefused() throws Exception {
        JsonNode artists = json("[{\"id\":\"b\",\"name\":\"Alex Dias\",\"score\":40}]");
        assertEquals("", MusicBrainzClient.artistIdNamed(artists, "Alex Dias"));
    }
}
