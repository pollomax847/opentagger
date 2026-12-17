package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.awt.Polygon;
import org.junit.Test;

/** Cover Flow en vraie perspective (2026-12-17) : voisines en trapèze tournées vers le centre, et tout tient dans le panneau. */
public class CoverFlowGeometryTest {

    private static int height(Polygon p, int a, int b) { return p.ypoints[b] - p.ypoints[a]; }

    @Test public void sideCoversAreTrapezoidsWhoseEdgeTowardTheCentreIsShorter() {
        // Points : haut-gauche, haut-droit, bas-droit, bas-gauche.
        Polygon right = CoverFlowPanel.coverOutline(800, 300, 280, CoverFlowPanel.tileTilt(1));
        assertTrue("à droite, le bord gauche (vers le centre) est plus petit", height(right, 0, 3) < height(right, 1, 2));
        Polygon left = CoverFlowPanel.coverOutline(300, 300, 280, CoverFlowPanel.tileTilt(-1));
        assertTrue("à gauche, le bord droit (vers le centre) est plus petit", height(left, 1, 2) < height(left, 0, 3));
        // Plus étroite que de face, mais pas réduite à un trait.
        int width = right.xpoints[1] - right.xpoints[0];
        assertTrue(width > 280 * 0.35 && width < 280 * 0.9);
    }

    @Test public void facingCoverIsAPlainSquare() {
        Polygon p = CoverFlowPanel.coverOutline(500, 300, 200, 0);
        assertEquals(200, p.xpoints[1] - p.xpoints[0]);
        assertEquals(200, height(p, 0, 3));
    }

    @Test public void neighboursLeaveAGapBesideTheCentreCoverAndStackOutwards() {
        double size = CoverFlowPanel.coverSize(1163, 630);
        assertTrue("pochette et reflet tiennent dans la hauteur", size * 1.5 + 630 * 0.40 - size / 2 <= 630 + size * 0.15);
        Polygon first = CoverFlowPanel.coverOutline(CoverFlowPanel.tileX(1, 581, size), 252, size * 0.8, CoverFlowPanel.tileTilt(1));
        assertTrue("écart entre la pochette centrale et la 1re voisine", first.xpoints[0] > 581 + size / 2);
        double prev = 581;
        for (int d = 1; d <= 4; d++) {
            double x = CoverFlowPanel.tileX(d, 581, size);
            assertTrue(x > prev);
            prev = x;
            assertEquals(581 - (x - 581), CoverFlowPanel.tileX(-d, 581, size), 1e-9);
        }
    }

    @Test public void centreCoverFollowsThePanelSize() {
        assertEquals(630 * 0.56, CoverFlowPanel.coverSize(1600, 630), 1e-9);   // limitée par la hauteur
        assertEquals(800 * 0.33, CoverFlowPanel.coverSize(800, 900), 1e-9);    // limitée par la largeur
        assertEquals(80, CoverFlowPanel.coverSize(100, 100), 1e-9);            // jamais minuscule
    }
}
