package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

/** Un échec passager du rafraîchissement du jeton ne coupe plus les soumissions pour tout un enregistrement (2026-12-07). */
public class MusicBrainzOAuthRefreshTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static MusicBrainzOAuth.RefreshOutcome of(int status, String body) throws Exception {
        return MusicBrainzOAuth.classifyRefresh(status, body == null ? null : M.readTree(body));
    }

    @Test public void aBusyOrRateLimitedServerIsTransient() throws Exception {
        assertEquals(MusicBrainzOAuth.RefreshOutcome.TRANSIENT,
                of(503, "{\"error\": \"The MusicBrainz web server is currently busy. Please try again later.\"}"));
        assertEquals(MusicBrainzOAuth.RefreshOutcome.TRANSIENT,
                of(503, "{\"error\": \"Your requests are exceeding the allowable rate limit.\"}"));
        assertEquals(MusicBrainzOAuth.RefreshOutcome.TRANSIENT, of(429, "{\"error\": \"slow down\"}"));
        assertEquals("page HTML d'un proxy", MusicBrainzOAuth.RefreshOutcome.TRANSIENT, of(502, null));
    }

    @Test public void aRefusedTokenIsDefinitive() throws Exception {
        assertEquals(MusicBrainzOAuth.RefreshOutcome.REJECTED, of(400, "{\"error\": \"invalid_grant\"}"));
        assertEquals(MusicBrainzOAuth.RefreshOutcome.REJECTED, of(401, "{\"error\": \"invalid_client\"}"));
    }

    @Test public void aNewTokenIsUsed() throws Exception {
        assertEquals(MusicBrainzOAuth.RefreshOutcome.OK,
                of(200, "{\"access_token\": \"x\", \"token_type\": \"Bearer\", \"expires_in\": 3600}"));
    }
}
