package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Vote par dossier d'après les empreintes (AlbumVote) et classement des candidats AcoustID — données synthétiques. */
public class AlbumVoteTest {

    private static final String[] TITLES = {"Un", "Deux", "Trois", "Quatre", "Cinq", "Six"};
    private static final int[] SECS = {200, 210, 220, 230, 240, 250};

    private static MusicBrainzClient.ReleaseTracklist album(String id, String name) {
        List<MusicBrainzClient.ReleaseTrack> t = new ArrayList<>();
        for (int i = 0; i < TITLES.length; i++)
            t.add(new MusicBrainzClient.ReleaseTrack(1, i + 1, TITLES.length, TITLES[i], "Groupe", "rec-" + i, SECS[i] * 1000, "", "", ""));
        return new MusicBrainzClient.ReleaseTracklist(id, name, "Groupe", "", "2001", "", false, t,
                "", "", "Official", "", "", "", "", "", "2001", null);
    }

    /** Fichier i : son empreinte désigne rec-i, présent sur l'album « alb » et sur un single propre à ce morceau. */
    private static AlbumVote.FileFp file(int i, int durationSec) {
        List<AcoustIdClient.ReleaseHit> hits = List.of(
                new AcoustIdClient.ReleaseHit("rec-" + i, TITLES[i], "alb", "Le disque", 1, i + 1, TITLES.length),
                new AcoustIdClient.ReleaseHit("rec-" + i, TITLES[i], "single-" + i, TITLES[i], 1, 1, 2));
        return new AlbumVote.FileFp("f" + i, durationSec, 0, 0, hits);
    }

    private static AlbumFirst.Lookup lookup(Map<String, MusicBrainzClient.ReleaseTracklist> byId) {
        return new AlbumFirst.Lookup() {
            @Override public List<MusicBrainzClient.ReleaseRef> searchReleases(String album, String artist, int limit) { return List.of(); }
            @Override public MusicBrainzClient.ReleaseTracklist lookupRelease(String id) { return byId.get(id); }
        };
    }

    @Test public void theReleaseMostFilesPointToIsChosenAndEachFileGetsItsTrack() throws Exception {
        List<AlbumVote.FileFp> files = new ArrayList<>();
        for (int i = 0; i < 6; i++) files.add(file(i, SECS[i] + 2));
        Map<String, MusicBrainzClient.ReleaseTracklist> db = new HashMap<>();
        db.put("alb", album("alb", "Le disque"));
        AlbumFirst.Decision d = AlbumVote.decide(files, 6, "N'importe quoi", lookup(db));
        assertNotNull(d);
        assertEquals("alb", d.release().releaseMbid());
        assertEquals(6, d.trackById().size());
        assertEquals(3, d.trackById().get("f2").trackNo());
    }

    @Test public void halfTheFolderIsNotEnough() throws Exception {
        List<AlbumVote.FileFp> files = new ArrayList<>();
        for (int i = 0; i < 3; i++) files.add(file(i, SECS[i]));
        for (int i = 3; i < 6; i++) files.add(new AlbumVote.FileFp("f" + i, SECS[i], 0, 0, List.of()));   // inconnus d'AcoustID
        assertTrue(AlbumVote.tally(files, 6, "").isEmpty());
        assertNull(AlbumVote.decide(files, 6, "", lookup(Map.of("alb", album("alb", "Le disque")))));
    }

    @Test public void aTrackMoreThanTenSecondsOffIsNotThatFile() {
        List<AlbumVote.FileFp> files = new ArrayList<>();
        for (int i = 0; i < 6; i++) files.add(file(i, i == 4 ? SECS[i] + 25 : SECS[i]));
        Map<String, MusicBrainzClient.ReleaseTrack> m = AlbumVote.assign(files, album("alb", "Le disque"));
        assertEquals(5, m.size());
        assertFalse(m.containsKey("f4"));
    }

    @Test public void aTrackWhoseTitleContradictsTheFingerprintIsRefused() {
        // L'empreinte dit « Deux » mais la piste de la parution reliée au même enregistrement s'appelle autrement (lien périmé).
        List<AcoustIdClient.ReleaseHit> hits = List.of(new AcoustIdClient.ReleaseHit("rec-1", "Tout autre chose", "alb", "Le disque", 1, 2, 6));
        Map<String, MusicBrainzClient.ReleaseTrack> m = AlbumVote.assign(List.of(new AlbumVote.FileFp("f1", 210, 0, 0, hits)), album("alb", "Le disque"));
        assertTrue(m.isEmpty());
    }

    /** Vu le 2026-12-06 : « Les Lois de la nature » de De Palmas, chaque empreinte reliée à la piste VOISINE de celle que le
     *  fichier nomme (même durée), Shazam donnant raison au nom. Le vote ne doit pas trancher. */
    @Test public void aFileWhoseNameIsAnotherTrackOfTheSameReleaseIsNotAssigned() throws Exception {
        String[][] rel = {{"3", "Mary Jane", "246"}, {"4", "La Seule qui sait", "247"}, {"6", "Laisse‐moi te dire", "255"},
                {"7", "Johnny & Joe", "249"}, {"8", "Donneurs de leçons", "291"}, {"9", "La Plaine", "238"}};
        List<MusicBrainzClient.ReleaseTrack> t = new ArrayList<>();
        for (String[] r : rel)
            t.add(new MusicBrainzClient.ReleaseTrack(1, Integer.parseInt(r[0]), 12, r[1], "Gérald de Palmas", "rec-" + r[0],
                    Integer.parseInt(r[2]) * 1000, "", "", ""));
        MusicBrainzClient.ReleaseTracklist lois = new MusicBrainzClient.ReleaseTracklist("lois", "Les Lois de la nature",
                "Gérald de Palmas", "", "1997", "", false, t, "", "", "Official", "", "", "", "", "", "1997", null);
        java.util.function.BiFunction<String, String, AcoustIdClient.ReleaseHit> hit = (no, title) ->
                new AcoustIdClient.ReleaseHit("rec-" + no, title, "lois", "Les Lois de la nature", 1, Integer.parseInt(no), 12);
        List<AlbumVote.FileFp> files = List.of(
                new AlbumVote.FileFp("04", 248, 0, 0, List.of(hit.apply("4", "La Seule qui sait")), "Mary Jane"),
                new AlbumVote.FileFp("06", 255, 0, 0, List.of(hit.apply("6", "Laisse‐moi te dire")), "Johnny and Joe"),
                new AlbumVote.FileFp("08", 292, 0, 0, List.of(hit.apply("8", "Donneurs de leçons")), "La plaine"));
        assertTrue(AlbumVote.assign(files, lois).isEmpty());
        assertNull(AlbumVote.decide(files, 3, "Les lois de la nature", lookup(Map.of("lois", lois))));
    }

    @Test public void aWrongNameThatIsNoTrackOfTheReleaseDoesNotStopTheVote() {
        // Le vote existe pour les noms faux : un titre qui ne désigne AUCUNE piste de la parution ne l'arrête pas.
        List<AlbumVote.FileFp> files = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            AlbumVote.FileFp f = file(i, SECS[i]);
            files.add(new AlbumVote.FileFp(f.id(), f.durationSec(), 0, 0, f.hits(), i == 2 ? "Piste inconnue du disque" : TITLES[i]));
        }
        assertEquals(6, AlbumVote.assign(files, album("alb", "Le disque")).size());
    }

    @Test public void theVoteStopsAsSoonAsAMajorityIsOutOfReach() {
        List<AlbumVote.FileFp> done = new ArrayList<>();
        done.add(new AlbumVote.FileFp("a", 200, 0, 0, List.of()));
        done.add(new AlbumVote.FileFp("b", 200, 0, 0, null));
        assertTrue(AlbumVote.canStillWin(done, 5));    // 3 fichiers restent : la majorité (3) est encore possible
        done.add(new AlbumVote.FileFp("c", 200, 0, 0, List.of()));
        assertFalse(AlbumVote.canStillWin(done, 5));   // 2 restent, il en faut 3
    }

    @Test public void theEditionClosestToTheFolderSizeComesFirst() {
        List<AlbumVote.FileFp> files = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            files.add(new AlbumVote.FileFp("f" + i, SECS[i], 0, 0, List.of(
                    new AcoustIdClient.ReleaseHit("rec-" + i, TITLES[i], "deluxe", "Le disque (Deluxe)", 1, i + 1, 18),
                    new AcoustIdClient.ReleaseHit("rec-" + i, TITLES[i], "alb", "Le disque", 1, i + 1, 6))));
        }
        assertEquals("alb", AlbumVote.tally(files, 6, "").get(0).releaseId());
    }

    // ── Classement des candidats AcoustID ──────────────────────────────────────────────────────────

    private static String rec(String id, String title, String artist, double duration, int sources, String album, int trackNo, int count) {
        return "{\"id\":\"" + id + "\",\"title\":\"" + title + "\",\"duration\":" + duration + ",\"sources\":" + sources + ","
                + "\"artists\":[{\"name\":\"" + artist + "\"}],\"releasegroups\":[{\"title\":\"" + album + "\",\"type\":\"Album\","
                + "\"releases\":[{\"id\":\"rel-" + id + "\",\"mediums\":[{\"position\":1,\"track_count\":" + count
                + ",\"tracks\":[{\"position\":" + trackNo + "}]}]}]}]}";
    }

    private static final MatchScorer.Prefs NO_PREFS = new MatchScorer.Prefs(new String[0], new String[0], Map.of());

    @Test public void amongVersionsTheOneThatFitsTheFileWins() throws Exception {
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.97,\"recordings\":["
                + rec("live", "Wonderwall (live)", "Oasis", 300, 9, "Familiar to Millions", 11, 18) + ","
                + rec("studio", "Wonderwall", "Oasis", 258, 6, "(What's the Story) Morning Glory?", 3, 12) + "]}]}";
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Wonderwall", "Oasis", "(What's the Story) Morning Glory?", 259, 3, 12, 1, 1995);
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json), f, f.album(), NO_PREFS);
        assertEquals("studio", r.get(0).mbid());
        assertNull(AcoustIdClient.ambiguityOf(r));          // deux versions d'un même morceau : pas une ambiguïté
    }

    @Test public void twoDifferentSongsAtEqualStrengthAreAmbiguous() throws Exception {
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.95,\"recordings\":["
                + rec("x", "Summer Sixteen", "Drake", 240, 3, "Single", 1, 1) + ","
                + rec("y", "Summer Deep", "T. Rex", 240, 3, "Other", 1, 1) + "]}]}";
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json),
                new MatchScorer.FileFacts("", "", "", 240, 0, 0, 0, 0), "", NO_PREFS);
        assertNotNull(AcoustIdClient.ambiguityOf(r));
    }

    @Test public void tagsAloneCannotOverrideAMuchBetterSupportedSong() throws Exception {
        // Les tags (faux) ressemblent au lien isolé ; un autre morceau est relié 20 fois à cette empreinte.
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.98,\"recordings\":["
                + rec("wrong", "Song A", "Artist A", 240, 1, "Album A", 5, 12) + ","
                + rec("right", "Song B", "Artist B", 241, 20, "Album B", 2, 10) + "]}]}";
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Song A", "Artist A", "Album A", 241, 5, 12, 1, 0);
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json), f, f.album(), NO_PREFS);
        assertEquals("le consensus passe devant la ressemblance aux tags", "right", r.get(0).mbid());
        assertNull(AcoustIdClient.ambiguityOf(r));
    }

    @Test public void withoutAnyConsensusTheFileDecidesBetweenVersions() throws Exception {
        // Même morceau, sources comparables : la ressemblance (durée) décide, sans ambiguïté.
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.98,\"recordings\":["
                + rec("edit", "Titanium (radio edit)", "David Guetta", 200, 4, "Single", 1, 2) + ","
                + rec("album", "Titanium", "David Guetta", 245, 5, "Nothing but the Beat", 12, 15) + "]}]}";
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Titanium", "David Guetta feat. Sia", "Nothing but the Beat", 246, 12, 15, 1, 2011);
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json), f, f.album(), NO_PREFS);
        assertEquals("album", r.get(0).mbid());
        assertNull(AcoustIdClient.ambiguityOf(r));
    }

    @Test public void theVersionWhoseDurationFitsBeatsAMoreSubmittedOneWithoutDuration() throws Exception {
        // Vu en direct (2026-12-05) : « Demons (a cappella) » sans durée, 49 soumissions, contre « Demons » 248 s, 4 soumissions.
        String acapella = "{\"id\":\"acap\",\"title\":\"Demons (a cappella)\",\"sources\":49,"
                + "\"artists\":[{\"name\":\"Fatboy Slim\",\"joinphrase\":\" feat. \"},{\"name\":\"Macy Gray\"}]}";
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.998,\"recordings\":["
                + rec("orig", "Demons", "Fatboy Slim", 248, 4, "Demons", 1, 4) + "," + acapella + "]}]}";
        MatchScorer.FileFacts f = new MatchScorer.FileFacts("Jared Moreno & Moombah Kids - Demons", "Fatboy Slim", "Demons - Single", 250, 1, 0, 0, 0);
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json), f, f.album(), NO_PREFS);
        assertEquals("orig", r.get(0).mbid());
        assertNull(AcoustIdClient.ambiguityOf(r));
    }

    @Test public void withoutAFileDurationTheMoreSubmittedVersionStillLeads() throws Exception {
        // Rien pour départager par la durée : la règle ne s'applique pas.
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.998,\"recordings\":["
                + rec("orig", "Demons", "Fatboy Slim", 248, 1, "Demons", 1, 4) + ","
                + rec("ext", "Demons (extended mix)", "Fatboy Slim", 400, 40, "Demons", 2, 4) + "]}]}";
        List<AcoustIdClient.Ranked> r = AcoustIdClient.rank(new ObjectMapper().readTree(json),
                new MatchScorer.FileFacts("", "", "", 0, 0, 0, 0, 0), "", NO_PREFS);
        assertEquals("ext", r.get(0).mbid());
    }

    @Test public void acoustIdHitsListEveryReleaseOfEveryStrongRecording() throws Exception {
        String json = "{\"status\":\"ok\",\"results\":[{\"id\":\"a\",\"score\":0.9,\"recordings\":["
                + rec("r1", "Un", "Groupe", 200, 2, "Le disque", 1, 6) + "]},{\"id\":\"b\",\"score\":0.4,\"recordings\":["
                + rec("r2", "Bruit", "Autre", 200, 1, "Autre", 1, 1) + "]}]}";
        List<AcoustIdClient.ReleaseHit> hits = AcoustIdClient.releaseHitsOf(new ObjectMapper().readTree(json), AlbumVote.MIN_SCORE);
        assertEquals(1, hits.size());
        assertEquals("rel-r1", hits.get(0).releaseId());
        assertEquals("Le disque", hits.get(0).releaseTitle());
        assertEquals(6, hits.get(0).trackCount());
    }
}
