package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.awt.Font;

import org.junit.Test;

/**
 * Fuite de polices (2026-12-04) : un deriveFont(BOLD) par cellule dessinée créait une police — et son
 * cache de glyphes — à chaque fois. UiFonts doit rendre la même instance pour une même demande.
 */
public class UiFontsTest {

    @Test public void sameRequestGivesSameInstance() {
        Font base = new Font(Font.DIALOG, Font.PLAIN, 13);
        Font bold = UiFonts.derive(base, Font.BOLD);
        assertTrue(bold.isBold());
        assertEquals(13f, bold.getSize2D(), 0f);
        for (int i = 0; i < 1000; i++) assertSame(bold, UiFonts.derive(base, Font.BOLD));
        // Une police égale (autre objet, mêmes nom/style/taille) — comme table.getFont() rendu à chaque appel.
        assertSame(bold, UiFonts.derive(new Font(Font.DIALOG, Font.PLAIN, 13), Font.BOLD));
    }

    @Test public void alreadyRightStyleReturnsBase() {
        Font base = new Font(Font.DIALOG, Font.PLAIN, 13);
        assertSame(base, UiFonts.derive(base, Font.PLAIN));
        assertSame(base, UiFonts.derive(base, Font.PLAIN, 13f));
    }

    @Test public void sizeIsPartOfTheKey() {
        Font base = new Font(Font.DIALOG, Font.PLAIN, 13);
        Font big = UiFonts.derive(base, Font.BOLD, 15f);
        assertEquals(15f, big.getSize2D(), 0f);
        assertSame(big, UiFonts.derive(base, Font.BOLD, 15f));
        assertTrue(big != UiFonts.derive(base, Font.BOLD));
    }

    @Test public void cacheStaysBounded() {
        for (int i = 0; i < 500; i++) UiFonts.derive(new Font(Font.DIALOG, Font.PLAIN, 13), Font.BOLD, 8f + i);
        assertTrue(UiFonts.cachedCount() <= 64);
    }
}
