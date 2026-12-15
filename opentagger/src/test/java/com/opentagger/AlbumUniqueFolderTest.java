package com.opentagger;

import static org.junit.Assert.assertEquals;

import com.opentagger.model.TagInfo;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.After;
import org.junit.Test;

/** Deux albums différents du même nom ne partagent plus un dossier (idée du %aunique de beets) — 2026-12-15. */
public class AlbumUniqueFolderTest {

    private static final Path ROOT = Paths.get("/tmp/ot-aunique-test-root").toAbsolutePath();
    private static final Path INCOMING = Paths.get("/tmp/ot-aunique-incoming/01 - Here Comes the Flood.mp3");

    @After public void forget() { FileRenamer.forgetAlbums(); }

    private static TagInfo album(String rg, String year, String type) {
        TagInfo t = new TagInfo();
        t.releaseGroupMbid = rg; t.originalYear = year; t.year = year; t.releaseType = type;
        return t;
    }

    @Test public void aDifferentAlbumWithTheSameNameGetsItsOwnFolder() {
        FileRenamer.knowAlbum(ROOT.resolve("Peter Gabriel/Peter Gabriel"), album("rg-1977", "1977", "album"));
        String out = FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Peter Gabriel/Peter Gabriel/01 - Here Comes the Flood",
                album("RG-1978", "1978", "album"));
        assertEquals("Peter Gabriel/Peter Gabriel [1978]/01 - Here Comes the Flood", out);
    }

    @Test public void anotherEditionOfTheSameAlbumStaysTogether() {
        FileRenamer.knowAlbum(ROOT.resolve("Peter Gabriel/Peter Gabriel"), album("rg-1977", "1977", "album"));
        String chemin = "Peter Gabriel/Peter Gabriel/01 - Moribund the Burgermeister";
        assertEquals(chemin, FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, chemin, album("RG-1977", "1977", "album")));
    }

    @Test public void aFileAlreadyInTheFolderIsNeverSplitOff() {
        Path dir = ROOT.resolve("Peter Gabriel/Peter Gabriel");
        FileRenamer.knowAlbum(dir, album("rg-1977", "1977", "album"));
        String chemin = "Peter Gabriel/Peter Gabriel/01 - Here Comes the Flood";
        assertEquals(chemin, FileRenamer.uniqueAlbumFolder(dir.resolve("old name.mp3"), ROOT, chemin, album("rg-1978", "1978", "album")));
    }

    @Test public void unknownFolderOrUntaggedFileChangesNothing() {
        String chemin = "Peter Gabriel/Peter Gabriel/01 - Here Comes the Flood";
        assertEquals(chemin, FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, chemin, album("rg-1978", "1978", "album")));
        FileRenamer.knowAlbum(ROOT.resolve("Peter Gabriel/Peter Gabriel"), album("rg-1977", "1977", "album"));
        assertEquals(chemin, FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, chemin, album("", "1978", "album")));
    }

    @Test public void sameYearFallsBackToTheTypeThenTheIdentifier() {
        FileRenamer.knowAlbum(ROOT.resolve("Bruce Springsteen/High Hopes"), album("rg-album", "2014", "album"));
        assertEquals("Bruce Springsteen/High Hopes [Single]/01 - High Hopes",
                FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Bruce Springsteen/High Hopes/01 - High Hopes",
                        album("rg-single", "2014", "single")));
        assertEquals("Bruce Springsteen/High Hopes [ab12cd34]/01 - High Hopes",
                FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Bruce Springsteen/High Hopes/01 - High Hopes",
                        album("ab12cd34-0000-4000-8000-000000000000", "2014", "album")));
    }

    @Test public void theNextTrackOfTheSecondAlbumJoinsItsSuffixedFolder() {
        FileRenamer.knowAlbum(ROOT.resolve("Peter Gabriel/Peter Gabriel"), album("rg-1977", "1977", "album"));
        FileRenamer.knowAlbum(ROOT.resolve("Peter Gabriel/Peter Gabriel [1978]"), album("rg-1978", "1978", "album"));
        assertEquals("Peter Gabriel/Peter Gabriel [1978]/02 - On the Air",
                FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Peter Gabriel/Peter Gabriel/02 - On the Air",
                        album("rg-1978", "1978", "album")));
        // Et un troisième album de la même année que le second : pas dans le dossier du second.
        assertEquals("Peter Gabriel/Peter Gabriel [rg-1978b]/01 - X",
                FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Peter Gabriel/Peter Gabriel/01 - X",
                        album("rg-1978b", "1978", "album")));
    }

    @Test public void discSubfoldersFollowTheAlbumFolder() {
        FileRenamer.knowAlbum(ROOT.resolve("Genesis/Live"), album("rg-a", "1973", "album;live"));
        assertEquals("Genesis/Live [1993]/Disc 01/01 - Watcher",
                FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, "Genesis/Live/Disc 01/01 - Watcher", album("rg-b", "1993", "album;live")));
    }

    @Test public void theCompilationsFolderItselfIsNeverSuffixed() {
        FileRenamer.knowAlbum(ROOT.resolve("Compilations"), album("rg-x", "2000", "album"));
        String chemin = "Compilations/01 - X";
        assertEquals(chemin, FileRenamer.uniqueAlbumFolder(INCOMING, ROOT, chemin, album("rg-y", "2001", "album")));
    }
}
