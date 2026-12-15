package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.opentagger.FolderReleaseAligner.FileTrack;
import com.opentagger.MusicBrainzClient.GroupRelease;
import com.opentagger.MusicBrainzClient.ReleaseTrack;
import com.opentagger.MusicBrainzClient.ReleaseTracklist;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** Une seule édition par album dans un dossier (cas réel « Bruce Springsteen/High Hopes », 2026-12-15). */
public class FolderReleaseAlignerTest {

    private static final int[] SECS = {0, 172, 209, 211, 238, 230, 249, 324, 259, 233, 456, 404, 300};

    private static ReleaseTracklist release(String id, String rg, String country, String type, int... trackNos) {
        List<ReleaseTrack> t = new ArrayList<>();
        int pos = 0;
        for (int n : trackNos)
            t.add(new ReleaseTrack(1, ++pos, trackNos.length, "Titre " + n, "Bruce Springsteen", "rec-" + n, SECS[n] * 1000, "", "trk-" + id + "-" + pos, ""));
        return new ReleaseTracklist(id, "High Hopes", "Bruce Springsteen", "", "2014", rg, false, t, country, "", "Official",
                "", "", "", "", type, "2014", null);
    }

    private static FileTrack file(int n, String release, String rg, boolean movable) {
        return new FileTrack("f" + n, "Titre " + n, "Bruce Springsteen", SECS[n], 1, 1, "rec-" + n, release, rg, "High Hopes", movable);
    }

    private static final ReleaseTracklist BR = release("br", "rg-album", "BR", "album", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    private static final ReleaseTracklist CA = release("ca", "rg-album", "CA", "album", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    private static final ReleaseTracklist SINGLE = release("single", "rg-single", "XW", "single", 1);

    private static FolderReleaseAligner.Lookup lookup(List<GroupRelease> editions, ReleaseTracklist... rels) {
        Map<String, ReleaseTracklist> m = new HashMap<>();
        for (ReleaseTracklist r : rels) m.put(r.releaseMbid(), r);
        return new FolderReleaseAligner.Lookup() {
            @Override public ReleaseTracklist release(String id) { return m.get(id); }
            @Override public List<GroupRelease> releasesOfGroup(String rg) { return editions; }
        };
    }

    /** Le dossier réel : piste 1 sur le single, 2–8 et 11 sur l'édition brésilienne, 9 sur la canadienne. */
    private static List<FileTrack> highHopes(boolean siblingsMovable) {
        List<FileTrack> f = new ArrayList<>();
        f.add(file(1, "single", "rg-single", true));
        for (int n : new int[]{2, 3, 4, 5, 6, 7, 8, 11}) f.add(file(n, "br", "rg-album", siblingsMovable));
        f.add(file(9, "ca", "rg-album", true));
        return f;
    }

    @Test public void theOddTracksJoinTheEditionThatHoldsTheWholeFolder() {
        var plan = FolderReleaseAligner.plan(highHopes(true), lookup(List.of(), BR, CA, SINGLE), 0);
        assertNotNull(plan);
        assertEquals("br", plan.release().releaseMbid());
        assertEquals(Set.of("f1", "f9"), plan.moves().keySet());
        assertEquals(1, plan.moves().get("f1").trackNo());
        assertEquals(9, plan.moves().get("f9").trackNo());
        assertEquals(10, plan.explained());
        assertEquals(10, plan.total());
    }

    @Test public void savedSiblingsDecideAndNeverMove() {
        var plan = FolderReleaseAligner.plan(highHopes(false), lookup(List.of(), BR, CA, SINGLE), 0);
        assertNotNull(plan);
        assertEquals("br", plan.release().releaseMbid());
        assertEquals(Set.of("f1", "f9"), plan.moves().keySet());

        // Les fichiers déjà enregistrés sont sur l'édition canadienne : c'est elle qui est retenue, même minoritaire.
        List<FileTrack> f = new ArrayList<>();
        for (int n : new int[]{1, 2, 3, 4, 5}) f.add(file(n, "br", "rg-album", true));
        f.add(file(6, "ca", "rg-album", false));
        f.add(file(7, "ca", "rg-album", false));
        plan = FolderReleaseAligner.plan(f, lookup(List.of(), BR, CA), 0);
        assertNotNull(plan);
        assertEquals("ca", plan.release().releaseMbid());
        assertEquals(Set.of("f1", "f2", "f3", "f4", "f5"), plan.moves().keySet());
    }

    @Test public void identifiersWrittenInCapitalsAreTheSameEdition() {
        List<FileTrack> f = new ArrayList<>();
        f.add(file(2, "BR", "rg-album", true));
        f.add(file(3, "br", "rg-album", true));
        assertNull(FolderReleaseAligner.plan(f, lookup(List.of(), BR), 0));
        assertEquals(List.of(), FolderReleaseAligner.mixedGroups(f));
    }

    @Test public void twoUnrelatedSinglesAreLeftAlone() {
        ReleaseTracklist a = release("a", "rg-a", "XW", "single", 1);
        ReleaseTracklist b = release("b", "rg-b", "XW", "single", 2);
        List<FileTrack> f = List.of(file(1, "a", "rg-a", true), file(2, "b", "rg-b", true));
        assertNull(FolderReleaseAligner.plan(f, lookup(List.of(), a, b), 0));
    }

    @Test public void aFileWhoseSongIsNotOnTheEditionKeepsItsOwn() {
        ReleaseTracklist deluxe = release("deluxe", "rg-album", "XE", "album", 12);
        List<FileTrack> f = new ArrayList<>();
        for (int n : new int[]{2, 3, 4}) f.add(file(n, "short", "rg-album", true));
        f.add(new FileTrack("bonus", "Live bonus", "Bruce Springsteen", 600, 12, 1, "rec-live", "deluxe", "rg-album", "High Hopes", true));
        ReleaseTracklist shortEd = release("short", "rg-album", "US", "album", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertNull(FolderReleaseAligner.plan(f, lookup(List.of(), shortEd, deluxe), 0));
    }

    @Test public void anotherEditionOfTheAlbumIsLookedUpWhenNoneHereHoldsEverything() {
        ReleaseTracklist e1 = release("e1", "rg-album", "US", "album", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        ReleaseTracklist e2 = release("e2", "rg-album", "GB", "album", 5, 6, 7, 8, 9, 11);
        ReleaseTracklist full = release("full", "rg-album", "XE", "album", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        List<FileTrack> f = new ArrayList<>();
        for (int n = 1; n <= 9; n++) f.add(file(n, "e1", "rg-album", true));
        f.add(file(11, "e2", "rg-album", true));
        List<GroupRelease> editions = List.of(
                new GroupRelease("e1", "High Hopes", "Official", "US", "2014", List.of("CD"), List.of(10)),
                new GroupRelease("e2", "High Hopes", "Official", "GB", "2014", List.of("CD"), List.of(6)),
                new GroupRelease("bootleg", "High Hopes", "Bootleg", "XE", "2014", List.of("CD"), List.of(12)),
                new GroupRelease("full", "High Hopes", "Official", "XE", "2014", List.of("CD"), List.of(12)));
        var lookup = lookup(editions, e1, e2, full);

        assertNull("sans recherche d'autres éditions : rien de sûr", FolderReleaseAligner.plan(f, lookup, 0));
        var plan = FolderReleaseAligner.plan(f, lookup, 4);
        assertNotNull(plan);
        assertEquals("full", plan.release().releaseMbid());
        assertEquals(10, plan.moves().size());
        assertEquals(11, plan.moves().get("f11").trackNo());
    }

    @Test public void mixedGroupsAreFoundByAlbumNameIgnoringCaseAndGenericNames() {
        List<FileTrack> f = new ArrayList<>();
        f.add(file(1, "single", "rg-single", true));
        f.add(new FileTrack("f2", "Titre 2", "x", 0, 2, 1, "rec-2", "br", "rg-album", "high hopes!", true));
        f.add(new FileTrack("u1", "A", "x", 0, 1, 1, "rec-a", "r1", "g1", "Unknown Album", true));
        f.add(new FileTrack("u2", "B", "x", 0, 2, 1, "rec-b", "r2", "g2", "Unknown Album", true));
        f.add(new FileTrack("o1", "C", "x", 0, 1, 1, "rec-c", "r3", "g3", "Other", true));
        f.add(new FileTrack("o2", "D", "x", 0, 2, 1, "rec-d", "r3", "g3", "Other", true));
        var groups = FolderReleaseAligner.mixedGroups(f);
        assertEquals(1, groups.size());
        assertEquals(2, groups.get(0).size());
    }
}
