package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** MBID fusionné : le miroir renvoie un 301 vers une adresse en http:// que le client HTTP ne suit pas depuis https (vu le
 *  2026-12-06). Suivi en https, sur le même serveur seulement. */
public class MbRedirectTest {

    private static final String FROM = "https://musicbrainz.codeshy.com/ws/2/release/ca970f8c-3b35-488f-983e-92d92cd54c12"
            + "?fmt=json&inc=recordings+artist-credits+release-groups+labels";

    @Test public void aDowngradeToHttpOnTheSameMirrorIsFollowedInHttps() {
        assertEquals("https://musicbrainz.codeshy.com/ws/2/release/ccb7fc64-2749-4b03-b4ed-c7dd6518f9e2"
                        + "?inc=recordings+artist-credits+release-groups+labels&fmt=json",
                MusicBrainzClient.sameHostRedirect(FROM, "http://musicbrainz.codeshy.com/ws/2/release/"
                        + "ccb7fc64-2749-4b03-b4ed-c7dd6518f9e2?inc=recordings+artist-credits+release-groups+labels&fmt=json"));
    }

    @Test public void aRelativeLocationStaysOnTheSameServer() {
        assertEquals("https://musicbrainz.codeshy.com/ws/2/release/ccb7fc64?fmt=json",
                MusicBrainzClient.sameHostRedirect(FROM, "/ws/2/release/ccb7fc64?fmt=json"));
    }

    @Test public void anotherServerOrPortOrTheSameAddressIsNotFollowed() {
        assertNull(MusicBrainzClient.sameHostRedirect(FROM, "http://example.org/ws/2/release/x"));
        assertNull(MusicBrainzClient.sameHostRedirect(FROM, "http://musicbrainz.codeshy.com:8080/ws/2/release/x"));
        assertNull(MusicBrainzClient.sameHostRedirect(FROM, FROM));
        assertNull(MusicBrainzClient.sameHostRedirect(FROM, ""));
        assertNull(MusicBrainzClient.sameHostRedirect(FROM, "ftp://musicbrainz.codeshy.com/x"));
    }
}
