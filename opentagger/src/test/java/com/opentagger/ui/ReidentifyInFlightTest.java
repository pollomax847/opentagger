package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.opentagger.model.FileEntry;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/** Les fichiers pris dans une demande de ré-identification et pas encore traités survivent à un redémarrage. */
public class ReidentifyInFlightTest {

    private Path dir;

    @After public void cleanUp() throws Exception {
        ReidentifyInFlight.useFileForTests(null);
        if (dir != null) try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    @Test public void whatWasTakenButNotDoneComesBackAfterARestart() throws Exception {
        dir = Files.createTempDirectory("otinflight");
        Path f = dir.resolve("reidentify_request.encours.txt");
        ReidentifyInFlight.useFileForTests(f);
        ReidentifyInFlight.taken(List.of("/m/a.mp3", "/m/b.mp3", "/m/c.mp3"));
        ReidentifyInFlight.done(new FileEntry(new File("/m/b.mp3"), new com.opentagger.model.TagInfo()));
        assertEquals(List.of("/m/a.mp3", "/m/c.mp3"), Files.readAllLines(f));

        ReidentifyInFlight.useFileForTests(f);   // nouvelle session : rien en mémoire, le fichier reste
        assertEquals(List.of("/m/a.mp3", "/m/c.mp3"), ReidentifyInFlight.leftovers());
        assertFalse(Files.exists(f));
    }

    @Test public void theFileGoesAwayOnceEverythingIsDone() throws Exception {
        dir = Files.createTempDirectory("otinflight");
        Path f = dir.resolve("reidentify_request.encours.txt");
        ReidentifyInFlight.useFileForTests(f);
        ReidentifyInFlight.taken(List.of("/m/a.mp3"));
        ReidentifyInFlight.done(new FileEntry(new File("/m/a.mp3"), new com.opentagger.model.TagInfo()));
        assertFalse(Files.exists(f));
        assertEquals(List.of(), ReidentifyInFlight.leftovers());
    }
}
