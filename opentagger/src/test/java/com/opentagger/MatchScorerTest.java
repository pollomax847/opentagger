package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opentagger.model.TagInfo;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Notes de ressemblance (MatchScorer) et leur emploi par MusicBrainzClient — données synthétiques, aucun réseau. */
public class MatchScorerTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final MatchScorer.Prefs NO_PREFS = new MatchScorer.Prefs(new String[0], new String[0], Map.of());

    private static MatchScorer.ReleaseFacts rel(String id, String title, String status, int year, int count, int trackNo) {
        return new MatchScorer.ReleaseFacts(id, title, status, "", List.of(), "Album", List.of(), year, count, trackNo, 1);
    }

    // ── Ressemblances élémentaires ─────────────────────────────────────────────────────────────────

    @Test public void theMainTitleIsEnoughToBeTheSameSong() {
        assertEquals(1.0, MatchScorer.titleScore("Titanium (feat. Sia)", "Titanium"), 1e-9);
        assertEquals(1.0, MatchScorer.titleScore("Wonderwall - Remastered", "Wonderwall"), 1e-9);
        assertEquals(1.0, MatchScorer.titleScore("Sweet Child O' Mine", "Sweet Child o’ Mine"), 1e-9);
        assertTrue(MatchScorer.titleScore("Angel", "Angel of Harlem") < 0.6);
    }

    @Test public void theFullTitleRanksVersions() {
        assertTrue(MatchScorer.titleRank("Wonderwall (live)", "Wonderwall (Live)") > MatchScorer.titleRank("Wonderwall (live)", "Wonderwall"));
    }

    @Test public void leadArtistIgnoresGuests() {
        assertEquals("David Guetta", MatchScorer.leadArtist("David Guetta feat. Sia"));
        assertEquals("David Guetta", MatchScorer.leadArtist("David Guetta (feat. Sia)"));
        assertEquals("AC/DC", MatchScorer.leadArtist("AC/DC"));
        assertEquals("Lil Nas X", MatchScorer.leadArtist("Lil Nas X"));
        assertEquals(1.0, MatchScorer.artistScore("David Guetta feat. Sia", "David Guetta"), 1e-9);
    }

    @Test public void lengthScoreIsFlatForThreeSecondsThenFalls() {
        assertEquals(1.0, MatchScorer.lengthScore(200, 203), 1e-9);
        assertEquals(0.0, MatchScorer.lengthScore(200, 240), 1e-9);
        assertTrue(MatchScorer.lengthScore(200, 210) > MatchScorer.lengthScore(200, 220));
    }

    @Test public void albumScoreToleratesEditionsButNotOtherAlbums() {
        assertEquals(1.0, MatchScorer.albumScore("1989", "1989"), 1e-9);
        assertEquals(0.9, MatchScorer.albumScore("1989", "1989 (Deluxe)"), 1e-9);
        assertTrue(MatchScorer.albumScore("Hits Total 2013", "Chilled") < 0.3);
        assertEquals(0.0, MatchScorer.albumScore("", "Chilled"), 1e-9);
    }

    @Test public void identityCatchesAnotherSongWithTheSameFirstWord() {
        assertEquals(1.0, MatchScorer.identity("Angel", "U2", "Angel", "U2"), 1e-9);
        assertTrue(MatchScorer.identity("Angel", "U2", "Angel of Harlem", "U2") < 0.75);
        assertTrue(MatchScorer.identityArtistGiven("Angel", "Angel of Harlem") < 0.75);
        assertEquals(1.0, MatchScorer.identityArtistGiven("Havana", "Havana (feat. Young Thug)"), 1e-9);
    }

    // ── Choix d'une parution ───────────────────────────────────────────────────────────────────────

    @Test public void theAlbumOfTheFolderWinsOverAnOfficialCompilation() {
        MatchScorer.FileFacts f = MatchScorer.FileFacts.NONE;
        double album = MatchScorer.releaseChoice(f, "Hits Total 2013", rel("a", "Hits Total 2013", "Promotion", 2013, 40, 7), NO_PREFS);
        double other = MatchScorer.releaseChoice(f, "Hits Total 2013", rel("b", "Chilled", "Official", 2012, 12, 3), NO_PREFS);
        assertTrue(album > other);
    }

    @Test public void trackNumberTrackCountAndYearPickTheEditionTheFileComesFrom() {
        // Piste 3/12 de 1995 : l'album d'origine, pas le best of de 40 titres ni la réédition de 2014.
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Song", "Band", "", 240, 3, 12, 1, 1995);
        double original = MatchScorer.releaseChoice(f, "", rel("o", "Album", "Official", 1995, 12, 3), NO_PREFS);
        double bestOf   = MatchScorer.releaseChoice(f, "", rel("b", "Best Of", "Official", 2005, 40, 17), NO_PREFS);
        double reissue  = MatchScorer.releaseChoice(f, "", rel("r", "Album", "Official", 2014, 14, 3), NO_PREFS);
        assertTrue(original > bestOf);
        assertTrue(original > reissue);
    }

    @Test public void withoutAnyHintOfficialStillBeatsPromotionWithBetterPreferences() {
        MatchScorer.Prefs prefs = new MatchScorer.Prefs(new String[]{"FR"}, new String[0], Map.of());
        MatchScorer.ReleaseFacts official = new MatchScorer.ReleaseFacts("o", "A", "Official", "US", List.of(), "Album", List.of(), 0, 0, 0, 0);
        MatchScorer.ReleaseFacts promo = new MatchScorer.ReleaseFacts("p", "A", "Promotion", "FR", List.of(), "Album", List.of(), 0, 0, 0, 0);
        assertTrue(MatchScorer.releaseChoice(MatchScorer.FileFacts.NONE, "", official, prefs)
                 > MatchScorer.releaseChoice(MatchScorer.FileFacts.NONE, "", promo, prefs));
    }

    @Test public void pairFitPrefersTheVersionWithTheFilesDuration() {
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Champagne Supernova", "Oasis", "", 449, 0, 0, 0, 0);
        double album = MatchScorer.pairFit(f, "Champagne Supernova", "Oasis", 448, "", null, NO_PREFS);
        double live  = MatchScorer.pairFit(f, "Champagne Supernova", "Oasis", 540, "", null, NO_PREFS);
        assertTrue(album > live);
    }

    // ── Lecture des réponses ───────────────────────────────────────────────────────────────────────

    @Test public void searchResultReleaseFactsUseTrackOffset() throws Exception {
        JsonNode r = M.readTree("{\"id\":\"r1\",\"title\":\"Stop the Clocks\",\"status\":\"Official\",\"date\":\"2006-11-20\","
                + "\"count\":3,\"track-count\":24,\"release-group\":{\"primary-type\":\"Album\",\"secondary-types\":[\"Compilation\"]},"
                + "\"media\":[{\"position\":3,\"format\":\"CD\",\"track-count\":4,\"track-offset\":2,\"track\":[{\"id\":\"t\",\"number\":\"3\",\"title\":\"x\"}]}]}");
        MatchScorer.ReleaseFacts f = MatchScorer.fromMbRelease(r);
        assertEquals(3, f.trackNo());
        assertEquals(3, f.discNo());
        assertEquals(4, f.trackCount());
        assertEquals(2006, f.year());
        assertEquals(List.of("Compilation"), f.secondaryTypes());
    }

    @Test public void acoustIdReleaseFactsFallBackToTheGroupTitle() throws Exception {
        JsonNode rg = M.readTree("{\"title\":\"Familiar to Millions\",\"type\":\"Album\",\"secondarytypes\":[\"Live\"]}");
        JsonNode rel = M.readTree("{\"id\":\"x\",\"date\":{\"year\":2000},\"track_count\":18,"
                + "\"mediums\":[{\"position\":1,\"format\":\"CD\",\"track_count\":18,\"tracks\":[{\"position\":11}]}]}");
        MatchScorer.ReleaseFacts f = MatchScorer.fromAcoustIdRelease(rg, rel);
        assertEquals("Familiar to Millions", f.title());
        assertEquals(11, f.trackNo());
        assertEquals(18, f.trackCount());
        assertEquals(2000, f.year());
    }

    // ── MusicBrainzClient ──────────────────────────────────────────────────────────────────────────

    @Test public void fuzzyQueryNeedsBothFieldsAndCarriesTheDuration() {
        assertEquals("+recording:(champagne~1 supernoova~1) +artist:(oassis~1) qdur:224",
                MusicBrainzClient.buildFuzzyQuery("Oassis", "Champagne Supernoova", 449));
        assertEquals("+recording:(sweet~1 child~1 o mine~1) +artist:(guns~1 n roses~1)",
                MusicBrainzClient.buildFuzzyQuery("Guns N' Roses", "Sweet Child O' Mine", 0));
        assertEquals("", MusicBrainzClient.buildFuzzyQuery("", "Song", 200));
        // Opérateurs Lucene et caractères spéciaux ne passent jamais dans la requête.
        assertEquals("+recording:(rock~1 roll~1) +artist:(ac dc)", MusicBrainzClient.buildFuzzyQuery("AC/DC", "Rock and Roll!", 0));
    }

    private static String recording(String id, String title, String artist, int lengthMs, String releaseTitle, int count, int luceneScore) {
        return "{\"id\":\"" + id + "\",\"score\":" + luceneScore + ",\"title\":\"" + title + "\",\"length\":" + lengthMs + ","
                + "\"artist-credit\":[{\"name\":\"" + artist + "\",\"artist\":{\"id\":\"a\",\"name\":\"" + artist + "\",\"sort-name\":\"" + artist + "\"}}],"
                + "\"releases\":[{\"id\":\"rel-" + id + "\",\"title\":\"" + releaseTitle + "\",\"status\":\"Official\",\"date\":\"1995\","
                + "\"release-group\":{\"id\":\"rg\",\"primary-type\":\"Album\"},"
                + "\"media\":[{\"position\":1,\"track-count\":" + count + ",\"track-offset\":0,\"track\":[{\"id\":\"t\",\"number\":\"1\",\"title\":\"" + title + "\"}]}]}]}";
    }

    @Test public void searchResultsAreScoredByLikenessNotByRelevance() {
        String json = "{\"recordings\":[" + recording("r1", "Angel of Harlem", "U2", 229000, "Rattle and Hum", 17, 100) + ","
                + recording("r2", "Angel", "U2", 300000, "Angel", 3, 95) + "]}";
        MusicBrainzClient mb = new MusicBrainzClient();
        List<TagInfo> r = mb.parseFromCache(json, "U2", "Angel");
        assertEquals("Angel", r.get(0).title);
        assertEquals(100, r.get(0).score);
        assertTrue(r.get(1).score < 75);
        // Sans requête : la pertinence MusicBrainz telle quelle, ordre MusicBrainz (comportement d'avant).
        List<TagInfo> raw = mb.parseFromCache(json);
        assertEquals("Angel of Harlem", raw.get(0).title);
        assertEquals(100, raw.get(0).score);
    }

    @Test public void atEqualLikenessTheFilesDurationDecides() {
        String json = "{\"recordings\":[" + recording("live", "Champagne Supernova", "Oasis", 540000, "Live", 10, 100) + ","
                + recording("studio", "Champagne Supernova", "Oasis", 449000, "Morning Glory", 12, 100) + "]}";
        MusicBrainzClient mb = new MusicBrainzClient();
        mb.setFileFacts(new MatchScorer.FileFacts("Champagne Supernova", "Oasis", "", 449, 0, 0, 0, 0));
        List<TagInfo> r = mb.parseFromCache(json, "Oasis", "Champagne Supernova");
        assertEquals("studio", r.get(0).recordingMbid);
        assertEquals(r.get(0).score, r.get(1).score);
    }

    @Test public void fuzzyResultsMustResembleTheArtistToo() {
        String json = "{\"recordings\":[" + recording("x", "Champagne Supernova", "Some Cover Band", 300000, "Covers", 10, 100) + "]}";
        MusicBrainzClient mb = new MusicBrainzClient();
        assertEquals(100, mb.parseFromCache(json, "Oasis", "Champagne Supernova", false).get(0).score);   // recherche exacte : artiste exigé
        assertTrue(mb.parseFromCache(json, "Oasis", "Champagne Supernova", true).get(0).score < 90);     // tolérante : jugé
    }

    @Test public void searchResultsGetTheDiscOfAMultiDiscRelease() {
        String json = "{\"recordings\":[{\"id\":\"r\",\"score\":100,\"title\":\"Wonderwall\",\"length\":258000,"
                + "\"artist-credit\":[{\"name\":\"Oasis\",\"artist\":{\"id\":\"a\",\"name\":\"Oasis\"}}],"
                + "\"releases\":[{\"id\":\"rel\",\"title\":\"Stop the Clocks\",\"status\":\"Official\",\"count\":2,"
                + "\"release-group\":{\"id\":\"rg\",\"primary-type\":\"Album\"},"
                + "\"media\":[{\"position\":2,\"track-count\":9,\"track-offset\":3,\"track\":[{\"id\":\"t\",\"number\":\"4\",\"title\":\"Wonderwall\"}]}]}]}]}";
        TagInfo t = new MusicBrainzClient().parseFromCache(json, "Oasis", "Wonderwall").get(0);
        assertEquals("2", t.discNo);
        assertEquals("2", t.discTotal);
        assertEquals("4", t.track);
        assertEquals("9", t.trackTotal);
    }

    @Test public void theReleaseMatchingTheFilesTrackAndCountIsChosen() {
        String json = "{\"recordings\":[{\"id\":\"r\",\"score\":100,\"title\":\"Song\",\"length\":240000,"
                + "\"artist-credit\":[{\"name\":\"Band\",\"artist\":{\"id\":\"a\",\"name\":\"Band\"}}],\"releases\":["
                + "{\"id\":\"best\",\"title\":\"Greatest\",\"status\":\"Official\",\"date\":\"2005\",\"release-group\":{\"id\":\"g1\",\"primary-type\":\"Album\"},"
                + "\"media\":[{\"position\":1,\"track-count\":40,\"track-offset\":16,\"track\":[{\"id\":\"t1\",\"number\":\"17\"}]}]},"
                + "{\"id\":\"orig\",\"title\":\"Debut\",\"status\":\"Official\",\"date\":\"1995\",\"release-group\":{\"id\":\"g2\",\"primary-type\":\"Album\"},"
                + "\"media\":[{\"position\":1,\"track-count\":12,\"track-offset\":2,\"track\":[{\"id\":\"t2\",\"number\":\"3\"}]}]}]}]}";
        MusicBrainzClient mb = new MusicBrainzClient();
        mb.setFileFacts(new MatchScorer.FileFacts("Song", "Band", "", 240, 3, 12, 0, 1995));
        TagInfo t = mb.parseFromCache(json, "Band", "Song").get(0);
        assertEquals("orig", t.releaseMbid);
        assertFalse(t.album.isBlank());
    }

    // ── Cas réels du 2026-12-05 (recherche tolérante : mauvais morceaux notés 70 à 100) ─────────────────

    private static double id(String qTitle, String qArtist, String title, String artist) {
        return MatchScorer.identity(qTitle, qArtist, title, artist);
    }

    @Test public void aSharedVersionTagDoesNotMakeTwoSongsAlike() {
        assertTrue(id("Wonderwall (Workout Version 148 BPM)", "Power Music Workout", "Gabriela (Workout Version 148 BPM)", "Power Music Workout") < 0.6);
        assertTrue(id("Tarantino (Workout Version 152 BPM)", "Power Music Workout", "Confessions (Workout Version 142 BPM)", "Power Music Workout") < 0.6);
        assertTrue(MatchScorer.titleScore("Wonderwall (Workout Version 148 BPM)", "Gabriela (Workout Version 148 BPM)") < 0.8);
    }

    @Test public void anotherVersionOfTheSameSongIsNotAccepted() {
        assertTrue("remix ≠ karaoké", id("My Only Wish (This Year) (Way 2 Nice Remix)", "Britney Spears", "My Only Wish (This Year) (karaoke)", "Britney Spears") < 0.9);
        assertTrue("remix ≠ original", id("My Only Wish (This Year) (Way 2 Nice Remix)", "Britney Spears", "My Only Wish (This Year)", "Britney Spears") < 0.9);
        assertTrue("a cappella ≠ instrumental", id("My Only Wish (This Year) (A cappella)", "Britney Spears", "My Only Wish (This Year) (instrumental)", "Britney Spears") < 0.9);
        assertTrue("153 BPM ≠ 128 BPM", id("Your Love (Workout Version 153 BPM)", "Power Music Workout", "Your Love (9PM) (Workout version 128 BPM)", "Power Music Workout") < 0.9);
        assertTrue("studio ≠ live", MatchScorer.identityArtistGiven("Wonderwall", "Wonderwall (live)") < 0.9);
    }

    @Test public void aCommonTitleByAnotherArtistIsNotTheSong() {
        assertTrue(id("Light", "Jake and the colors", "Light", "Laughing Colors") < 0.8);
    }

    @Test public void theSameSongStaysAtTheTop() {
        assertTrue(id("Champagne Supernoova", "Oassis", "Champagne Supernova", "Oasis") >= 0.9);
        assertEquals(1.0, id("Titanium (feat. Sia)", "David Guetta", "Titanium", "David Guetta"), 1e-9);
        assertEquals("« Live » dans le titre n'est pas une version live", 1.0, id("Live Forever", "Oasis", "Live Forever", "Oasis"), 1e-9);
        assertEquals(1.0, id("Wonderwall", "Oasis", "Wonderwall (Remastered)", "Oasis"), 1e-9);
        assertEquals(1.0, id("One Last Time (luke Shay Remix)", "Ariana Grande", "One Last Time (Luke Shay remix)", "Ariana Grande"), 1e-9);
        assertEquals(1.0, id("Heaven Takes You Home", "Swedish House Mafia", "Heaven Takes You Home", "Swedish House Mafia & Connie Constance"), 1e-9);
        assertTrue("deux versions d'un même morceau restent « le même morceau » pour AcoustID",
                MatchScorer.titleScore("Wonderwall (live)", "Wonderwall") >= 0.8);
    }

    @Test public void versionMarkersAreReadOnlyInTheVersionPart() {
        assertTrue(MatchScorer.versionMarkers("Live Forever").isEmpty());
        assertEquals(java.util.Set.of("live"), MatchScorer.versionMarkers("Song - Live at Wembley"));
        assertEquals(java.util.Set.of("acapella"), MatchScorer.versionMarkers("Song (A cappella)"));
        assertEquals(java.util.Set.of("karaoke"), MatchScorer.versionMarkers("Song [Karaoké Version]"));
    }

    /** 2026-12-05 : « Magic Carillon (Classic Rework) » (Shazam + nom du fichier) cherché sans sa parenthèse, et la
     *  version « Also Playable Mono remix » retenue. Seul le featuring se retire ; la version reste. */
    @Test public void onlyTheFeaturingIsStrippedNeverTheVersion() {
        assertEquals("Le coach", MatchScorer.withoutFeaturing("Le coach (feat. Vincenzo)"));
        assertEquals("All This Love", MatchScorer.withoutFeaturing("All This Love (feat. Harlœ)"));
        assertEquals("Same Girl", MatchScorer.withoutFeaturing("Same Girl (Duet with Usher)"));
        assertEquals("Song", MatchScorer.withoutFeaturing("Song (ft.Someone)"));
        assertEquals("Magic Carillon (Classic Rework)", MatchScorer.withoutFeaturing("Magic Carillon (Classic Rework)"));
        assertEquals("Dreamscape (Fort Romeau Remix)", MatchScorer.withoutFeaturing("Dreamscape (Fort Romeau Remix)"));
        assertEquals("Withdrawn (Live)", MatchScorer.withoutFeaturing("Withdrawn (Live)"));
        assertEquals("(feat. X)", MatchScorer.withoutFeaturing("(feat. X)"));   // jamais un titre vide
        // La remasterisation n'est pas une autre version : même enregistrement.
        assertEquals("So Good, So Right", MatchScorer.withoutFeaturing("So Good, So Right (REMASTERED 2024)"));
        assertEquals("Song", MatchScorer.withoutFeaturing("Song (2011 Remaster)"));
        assertEquals("Summer Jam (Hyper Rave Sped Up)", MatchScorer.withoutFeaturing("Summer Jam (Hyper Rave Sped Up)"));
        assertEquals("Feedback (Jody den Broeder Club Remix)",
                MatchScorer.withoutFeaturing("Feedback (Jody den Broeder Club Remix)"));
        // Et un candidat d'une autre version est bien reconnu comme tel.
        assertTrue(MatchScorer.versionAgreement("Magic Carillon (Classic Rework)",
                "Magic Carillon (Also Playable Mono remix)") < 1);
        assertTrue(MatchScorer.versionAgreement("Dreamscape (Fort Romeau Remix)", "Dreamscape") < 1);
        assertEquals(1.0, MatchScorer.versionAgreement("Le coach (feat. Vincenzo)", "Le coach"), 0);
    }
}
