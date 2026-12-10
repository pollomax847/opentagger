package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Recherche de compilations et complétion d'album qui tournent vraiment pendant un long taguage (2026-12-06). */
public class CompilationAndAlbumSlotsTest {

    private static boolean conflict(WorkerHub.TaskKind a, WorkerHub.TaskKind b) {
        return WorkerHub.conflictsWithForTests(a, b) || WorkerHub.conflictsWithForTests(b, a);
    }

    @Test public void compilationSearchRunsBesideEverythingThatDoesNotTouchTaggedFilesTheSameWay() {
        assertFalse(conflict(WorkerHub.TaskKind.COMPILATION_CLUSTER, WorkerHub.TaskKind.TAGGING));
        assertFalse(conflict(WorkerHub.TaskKind.COMPILATION_CLUSTER, WorkerHub.TaskKind.INFO_COMPLETER));
        assertFalse(conflict(WorkerHub.TaskKind.COMPILATION_CLUSTER, WorkerHub.TaskKind.SAVE));
        assertFalse(conflict(WorkerHub.TaskKind.COMPILATION_CLUSTER, WorkerHub.TaskKind.ALBUM_COMPLETION));
        assertTrue("deux recherches à la fois", conflict(WorkerHub.TaskKind.COMPILATION_CLUSTER, WorkerHub.TaskKind.COMPILATION_CLUSTER));
    }

    @Test public void albumCompletionRunsBesideThePasseCompleteAndTaggingButNotBesideSaving() {
        assertFalse(conflict(WorkerHub.TaskKind.ALBUM_COMPLETION, WorkerHub.TaskKind.INFO_COMPLETER));
        // Un lot de taguage nourri par le scan ne finit pas pendant des heures ; la complétion laisse alors ses PENDING au taguage.
        assertFalse(conflict(WorkerHub.TaskKind.ALBUM_COMPLETION, WorkerHub.TaskKind.TAGGING));
        assertTrue(conflict(WorkerHub.TaskKind.ALBUM_COMPLETION, WorkerHub.TaskKind.SAVE));
    }

    @Test public void releasesNeverCheckedOrWithNewAnchorsComeFirstThenThoseBesideUnidentifiedFiles() {
        Map<String, Integer> anchors = new HashMap<>();
        Map<String, Boolean> beside = new HashMap<>();
        Map<String, long[]> checked = new HashMap<>();
        anchors.put("vu-ancien", 5);      beside.put("vu-ancien", true);   checked.put("vu-ancien", new long[] { 5, 100 });
        anchors.put("vu-recent", 3);      beside.put("vu-recent", true);   checked.put("vu-recent", new long[] { 3, 900 });
        anchors.put("ancres-changees", 4); beside.put("ancres-changees", false); checked.put("ancres-changees", new long[] { 2, 50 });
        anchors.put("jamais-a-cote", 2);  beside.put("jamais-a-cote", true);
        anchors.put("jamais-loin", 2);    beside.put("jamais-loin", false);

        List<String> order = AlbumCompletionWorker.releaseOrder(anchors, beside, checked);
        assertEquals(List.of("jamais-a-cote", "jamais-loin", "ancres-changees", "vu-ancien", "vu-recent"), order);
        assertTrue(AlbumCompletionWorker.isDue("ancres-changees", 4, checked));
        assertFalse(AlbumCompletionWorker.isDue("vu-recent", 3, checked));
    }

    private static FileEntry tagged(String path, String album, String albumArtist) {
        TagInfo r = new TagInfo();
        r.album = album; r.albumArtist = albumArtist; r.recordingMbid = "rec";
        FileEntry e = new FileEntry(new File(path), new TagInfo());
        e.result = r;
        e.status = FileEntry.Status.TAGGED;
        return e;
    }

    @Test public void aMatchIsAppliedOnlyIfTheFileDidNotChangeSinceTheSearch() {
        FileEntry e = tagged("/m/Stars 80/01 - x.mp3", "Stars 80", "Various Artists");
        CompilationClusterWorker.CompilationMatch m =
                new CompilationClusterWorker.CompilationMatch(e, e.result.copy(), "Stars 80", e.result);
        assertTrue(m.stillCurrent());
        e.result = e.result.copy();   // ré-identifié / complété / réenregistré entre-temps
        assertFalse(m.stillCurrent());
        FileEntry f = tagged("/m/a.mp3", "A", "B");
        CompilationClusterWorker.CompilationMatch n =
                new CompilationClusterWorker.CompilationMatch(f, f.result.copy(), "A", f.result);
        f.status = FileEntry.Status.IDENTIFIED;   // repassé en « à enregistrer »
        assertFalse(n.stillCurrent());
    }

    @Test public void compilationLookingTracksAreSearchedFirst() {
        String[] series = { "Stars 80", "NRJ" };
        assertTrue(CompilationClusterWorker.looksLikeCompilationTrack(tagged("/m/x/01.mp3", "Tubes 2023", "Various Artists"), series));
        assertTrue(CompilationClusterWorker.looksLikeCompilationTrack(tagged("/m/NRJ Hits 2019/01.mp3", "Feel It Still", "Portugal. The Man"), series));
        assertFalse(CompilationClusterWorker.looksLikeCompilationTrack(tagged("/m/Muse/Drones/01.mp3", "Drones", "Muse"), series));
    }

    @Test public void aTrackResetForReidentificationDuringThePassIsSkippedNotACrash() {
        FileEntry f = tagged("/m/NRJ Hits 2019/01.mp3", "Feel It Still", "Portugal. The Man");
        f.result = null;                          // ré-identification de toute la bibliothèque (2026-12-09)
        f.status = FileEntry.Status.PENDING;
        assertFalse(CompilationClusterWorker.looksLikeCompilationTrack(f, new String[]{ "NRJ" }));
    }

    @Test public void aBackgroundPassReadsACopyOfTheTableTakenOnTheEdtNotTheListTheScanIsFilling() throws Exception {
        FileTableModel m = new FileTableModel();
        javax.swing.SwingUtilities.invokeAndWait(() -> { m.add(tagged("/m/a.mp3", "A", "B")); m.add(tagged("/m/b.mp3", "A", "B")); });
        List<FileEntry> snap = m.snapshot();   // fil du test = pas l'EDT, comme doInBackground()
        java.util.Iterator<FileEntry> it = snap.iterator();
        it.next();
        javax.swing.SwingUtilities.invokeAndWait(() -> m.add(tagged("/m/c.mp3", "A", "B")));   // le scan continue
        it.next();                              // allEntries() levait ConcurrentModificationException ici
        assertEquals(2, snap.size());
        assertEquals(3, m.snapshot().size());
    }

    @Test public void aTrackRelinkedToACompilationTakesTheWholeReleaseContextOfThatCompilation() {
        TagInfo studio = new TagInfo();
        studio.artist = "David Guetta"; studio.title = "Memories"; studio.recordingMbid = "rec";
        studio.album = "One Love"; studio.albumArtist = "David Guetta"; studio.albumArtistMbid = "guetta-id";
        studio.releaseMbid = "one-love"; studio.releaseGroupMbid = "rg-one-love"; studio.releaseType = "album";
        studio.barcode = "111"; studio.label = "Virgin"; studio.country = "FR"; studio.year = "2009"; studio.track = "4";
        com.opentagger.MusicBrainzClient.ReleaseTracklist tl = new com.opentagger.MusicBrainzClient.ReleaseTracklist(
                "nrj-2010", "NRJ Hit Music Only 2010", "Various Artists", "Various Artists", "2010", "rg-nrj", true,
                List.of(), "FR", "222", "Official", "Warner", "CAT1", "Latn", TaggingWorker.VARIOUS_ARTISTS_MBID,
                "album;compilation", "2010", null);

        CompilationClusterWorker.relinkToRelease(studio, tl, "NRJ Hit Music Only 2010", "nrj-2010");

        assertEquals("NRJ Hit Music Only 2010", studio.album);
        assertEquals("Various Artists", studio.albumArtist);
        assertEquals(TaggingWorker.VARIOUS_ARTISTS_MBID, studio.albumArtistMbid);
        assertEquals("nrj-2010", studio.releaseMbid);
        assertEquals("rg-nrj", studio.releaseGroupMbid);
        assertEquals("album;compilation", studio.releaseType);
        assertEquals("222", studio.barcode);
        assertEquals("Warner", studio.label);
        assertEquals("2010", studio.year);
        assertEquals("1", studio.isCompilation);
        assertEquals("le morceau ne change pas", "rec", studio.recordingMbid);
        assertEquals("David Guetta", studio.artist);
    }
}
