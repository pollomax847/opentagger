package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** Ré-identification de toute la bibliothèque servie par tranches (2026-12-09). */
public class ReidentifyQueueTest {

    @Test public void aChunkOfExistingPathsBecomesTheRequestAndLeavesTheQueue() throws Exception {
        Path dir = Files.createTempDirectory("rq");
        Path queue = dir.resolve(ReidentifyQueue.QUEUE), req = dir.resolve("reidentify_request.txt");
        Files.write(queue, List.of("/a/1.mp3", "/a/gone.mp3", "", "/a/2.mp3", "/b/3.mp3", "/b/4.mp3"));
        Set<String> onDisk = Set.of("/a/1.mp3", "/a/2.mp3", "/b/3.mp3", "/b/4.mp3");

        ReidentifyQueue.Taken t = ReidentifyQueue.takeChunk(queue, req, 2, onDisk::contains);
        assertEquals(2, t.requested());
        assertEquals(1, t.missing());
        assertEquals(2, t.left());
        assertEquals(List.of("/a/1.mp3", "/a/2.mp3"), Files.readAllLines(req));
        assertEquals(List.of("/b/3.mp3", "/b/4.mp3"), Files.readAllLines(queue));
        assertEquals(List.of("/a/gone.mp3"), Files.readAllLines(dir.resolve(ReidentifyQueue.MISSING)));

        Files.delete(req);                                   // l'appli a pris la demande
        t = ReidentifyQueue.takeChunk(queue, req, 2, onDisk::contains);
        assertEquals(2, t.requested());
        assertEquals(0, t.left());
        assertEquals(List.of("/b/3.mp3", "/b/4.mp3"), Files.readAllLines(req));
        assertFalse("file vide : supprimée", Files.exists(queue));
    }

    @Test public void aQueueOfVanishedFilesWritesNoRequest() throws Exception {
        Path dir = Files.createTempDirectory("rq");
        Path queue = dir.resolve(ReidentifyQueue.QUEUE), req = dir.resolve("reidentify_request.txt");
        Files.write(queue, List.of("/x/1.mp3", "/x/2.mp3"));
        ReidentifyQueue.Taken t = ReidentifyQueue.takeChunk(queue, req, 5, p -> false);
        assertEquals(0, t.requested());
        assertEquals(2, t.missing());
        assertFalse(Files.exists(req));
        assertFalse(Files.exists(queue));
    }
}
