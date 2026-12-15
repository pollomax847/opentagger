package com.opentagger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.Test;

/** Pochette trop petite ou pas carrée : on cherche mieux chez le fournisseur suivant (minwidth de fetchart) — 2026-12-15. */
public class CoverMinSizeTest {

    @Test public void sizeIsReadFromTheHeader() throws Exception {
        Path dir = Files.createTempDirectory("ot-cover");
        Path png = dir.resolve("a.png");
        ImageIO.write(new BufferedImage(640, 600, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        Path jpg = dir.resolve("b.jpg");
        ImageIO.write(new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB), "jpg", jpg.toFile());
        Path junk = dir.resolve("c.jpg");
        Files.writeString(junk, "pas une image");
        try {
            assertArrayEquals(new int[]{640, 600}, TagEnrichment.imageSize(png));
            assertArrayEquals(new int[]{300, 300}, TagEnrichment.imageSize(jpg));
            assertNull(TagEnrichment.imageSize(junk));
        } finally {
            for (Path p : new Path[]{png, jpg, junk}) Files.deleteIfExists(p);
            Files.deleteIfExists(dir);
        }
    }

    @Test public void largeAndRoughlySquare() {
        assertTrue(TagEnrichment.coverLargeEnough(1200, 1200, 500));
        assertTrue(TagEnrichment.coverLargeEnough(640, 600, 500));
        assertFalse(TagEnrichment.coverLargeEnough(300, 300, 500));
        assertFalse("vignette de vidéo 16:9", TagEnrichment.coverLargeEnough(1280, 720, 500));
        assertFalse(TagEnrichment.coverLargeEnough(0, 0, 500));
        assertTrue(TagEnrichment.coverLargeEnough(300, 300, 0));
    }
}
