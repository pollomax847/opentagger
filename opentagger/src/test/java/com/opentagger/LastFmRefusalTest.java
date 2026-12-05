package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import org.junit.After;
import org.junit.Test;

/** Refus de la clé Last.fm (2026-12-05 : 403 « Pro Required », erreur 33, sur toutes les méthodes). */
public class LastFmRefusalTest {

    @After public void reset() { LastFmClient.resetRefusalForTests(); }

    @Test public void aProRequiredRefusalCutsLastFmForTheSession() {
        LastFmClient.noteRefusal(403, "{\"message\":\"Pro Required - The owner of this API key must have an active Pro subscription"
                + " to call this method\",\"error\":33}");
        assertNotNull(LastFmClient.keyRefused());
        assertTrue(LastFmClient.keyRefused().contains("erreur 33"));
    }

    @Test public void aRequestLevelErrorDoesNotCutLastFm() {
        LastFmClient.noteRefusal(400, "{\"message\":\"The artist you supplied could not be found\",\"error\":6}");
        LastFmClient.noteRefusal(429, "{\"message\":\"Rate limit exceeded\",\"error\":29}");
        LastFmClient.noteRefusal(503, "<html>Service Unavailable</html>");
        assertNull(LastFmClient.keyRefused());
    }

    @Test public void invalidAndSuspendedKeysAreKeyLevel() {
        assertTrue(LastFmClient.isKeyLevelError(10));
        assertTrue(LastFmClient.isKeyLevelError(26));
        assertTrue(LastFmClient.isKeyLevelError(33));
        assertFalse(LastFmClient.isKeyLevelError(6));
        assertFalse(LastFmClient.isKeyLevelError(29));
    }

    @Test public void logsNeverCarryTheKey() {
        URI u = URI.create("https://ws.audioscrobbler.com/2.0/?method=artist.getInfo&artist=Oasis&api_key=0123456789abcdef&format=json");
        String shown = LastFmClient.withoutKey(u);
        assertFalse(shown.contains("0123456789abcdef"));
        assertEquals("https://ws.audioscrobbler.com/2.0/?method=artist.getInfo&artist=Oasis&api_key=…&format=json", shown);
    }
}
