package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/**
 * Carte « En cours » au-dessus du détail du fichier (2026-12-16) : avec 12 fichiers en cours, la carte prenait ~450 px et
 * repoussait titre, artiste, album… du fichier sélectionné hors de la fenêtre. Un fichier sélectionné réduit la carte.
 */
public class NowTaggingCardCompactTest {

    private final List<FileEntry> begun = new ArrayList<>();

    @After
    public void tearDown() {
        begun.forEach(NowTagging::end);
        NowTagging.clear();
    }

    private void beginFiles(int n) {
        for (int i = 0; i < n; i++) {
            TagInfo cur = new TagInfo();
            cur.artist = "Artiste " + i;
            cur.title = "Titre " + i;
            FileEntry e = new FileEntry(new File("/tmp/ot-test/" + i + ".flac"), cur);
            begun.add(e);
            NowTagging.begin(e);
        }
    }

    @Test
    public void aSelectedFileShrinksTheCardSoItsTagsStayVisible() {
        beginFiles(12);
        NowTaggingCard card = new NowTaggingCard(List::of);
        card.refresh();
        int full = card.getPreferredSize().height;

        card.setCompact(true);
        int compact = card.getPreferredSize().height;

        assertEquals(NowTaggingCard.ROWS_WITH_DETAIL + 1, card.rowsShown(NowTagging.snapshot()));   // + « et N autre(s) »
        assertTrue("toute la liste : " + full + " px, réduite : " + compact + " px", compact < full);
        assertTrue("la carte réduite laisse la place au détail : " + compact + " px", compact <= 180);

        card.setCompact(false);
        assertEquals("sans sélection, toute la liste revient", full, card.getPreferredSize().height);
    }

    @Test
    public void fewFilesAreAllShownEvenWithASelectedFile() {
        beginFiles(2);
        NowTaggingCard card = new NowTaggingCard(List::of);
        card.setCompact(true);
        card.refresh();
        assertEquals(2, card.rowsShown(NowTagging.snapshot()));
    }
}
