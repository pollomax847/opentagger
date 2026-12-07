package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class DuplicateReserveTest {

    private static FileEntry entry(String name) { return new FileEntry(new File(name), new TagInfo()); }

    private static final Map<String, Long> SIZE = new HashMap<>();

    private static long size(FileEntry e) { return SIZE.getOrDefault(e.file.getName(), 0L); }

    @Test
    public void theBestCopyStaysAndTheOthersGoToTheReserve() {
        FileEntry a = entry("sos.mp3"), b = entry("sos (2).mp3"), c = entry("sos (3).mp3");
        SIZE.put("sos.mp3", 5_000_000L); SIZE.put("sos (2).mp3", 5_300_000L); SIZE.put("sos (3).mp3", 4_900_000L);
        List<FileEntry> extra = AlbumCompletionWorker.surplusCopies(List.of(a, b, c), DuplicateReserveTest::size);
        assertEquals(2, extra.size());
        assertTrue("la plus grosse (meilleure) reste", !extra.contains(b));
        assertTrue(extra.contains(a) && extra.contains(c));
    }

    @Test
    public void onTiesTheFirstCopyStays() {
        FileEntry a = entry("a.mp3"), b = entry("b.mp3");
        SIZE.put("a.mp3", 1L); SIZE.put("b.mp3", 1L);
        List<FileEntry> extra = AlbumCompletionWorker.surplusCopies(List.of(a, b), DuplicateReserveTest::size);
        assertEquals(List.of(b), extra);
    }

    @Test
    public void aSingleCopyIsNeverSurplus() {
        assertTrue(AlbumCompletionWorker.surplusCopies(List.of(entry("x.mp3")), DuplicateReserveTest::size).isEmpty());
        assertTrue(AlbumCompletionWorker.surplusCopies(null, DuplicateReserveTest::size).isEmpty());
    }

    @Test
    public void aCopyIsClaimedOnlyByAnotherRelease() {
        FileEntry copy = entry("copie.mp3");
        Map<String, List<AlbumCompletionWorker.SurplusCopy>> reserve = new HashMap<>();
        reserve.computeIfAbsent("rec-sos", k -> new ArrayList<>()).add(new AlbumCompletionWorker.SurplusCopy(copy, "release-B"));

        assertNull("la release d'origine ne le reprend pas", AlbumCompletionWorker.claimSurplus(reserve, "rec-sos", "release-B"));
        assertSame(copy, AlbumCompletionWorker.claimSurplus(reserve, "rec-sos", "release-A"));
        assertNull("une copie ne sert qu'une fois", AlbumCompletionWorker.claimSurplus(reserve, "rec-sos", "release-A"));
    }

    @Test
    public void anUnknownRecordingOrBlankIdClaimsNothing() {
        Map<String, List<AlbumCompletionWorker.SurplusCopy>> reserve = new HashMap<>();
        assertNull(AlbumCompletionWorker.claimSurplus(reserve, "rec-x", "A"));
        assertNull(AlbumCompletionWorker.claimSurplus(reserve, "", "A"));
        assertNull(AlbumCompletionWorker.claimSurplus(null, "rec-x", "A"));
    }

    @Test
    public void aReservedCopyWhoseFileNameIsAnotherSongIsNotGivenAway() {
        // Premier créneau réel, 2026-12-06 : 2 doublons sur 9 portaient l'identification d'une autre chanson.
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("La Zarra -  Sans moi  (Lyrics video).mp3", "My Salsa"));
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("Mi Gna.mp3", "Tu ne le vois pas"));
        // Les 7 bons du même créneau.
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("07 - Si on Disait (3).mp3", "Si on disait"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("12 - Master KG - Jerusalema (feat. Nomcebo Zikode) (Edit).mp3", "Jerusalema"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("Slimane - La Recette (Clip Officiel).mp3", "La Recette"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("Angèle - Libre [ CLIP OFFICIEL ].mp3", "Libre"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("P!NK - Walk Me Home (Official Video) (2).mp3", "Walk Me Home"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle(
                "Mark Ronson - Nothing Breaks Like a Heart (Official Video) ft. Miley Cyrus (2).mp3", "Nothing Breaks Like a Heart"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("M. Pokora - Les planètes (Clip officiel).mp3", "Les Planètes"));
        // Créneau de 22:17 : une autre version dans le nom, et l'inverse (même chanson écrite autrement).
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle(
                "Merle Haggard - Things Aren't Funny Anymore [D Karaoke].mp3", "Things Aren’t Funny Anymore"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("05 Gunfight At The Ok Coral.mp3", "Gunfight at O.K. Corral"));
        assertFalse("un mashup n'est pas l'original", AlbumCompletionWorker.fileNameAgreesWithTitle(
                "Chris Brown X Pretty Ricky - Summer Too Hot Your Body (Glenn-D Mashup) (Dirty) 90.mp3", "Summer Too Hot"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle(
                "26. Une Jolie Fleur (Dans Une Peau D'Vache) (Mono).mp3", "Une jolie fleur (dans une peau d’ vache)"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("68. Tonton Nestor (Album Version).mp3", "Tonton Nestor"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("121. A L' Ombre Des Maris (Album Version).mp3", "À l’ombre des maris"));
        assertTrue("« X - Stereo » n'est pas « Artiste - Titre »", AlbumCompletionWorker.fileNameAgreesWithTitle("217 Breakaway - Stereo.mp3", "Breakaway"));
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("12 Fix (feat. Ol' Dirty Bastard).mp3", "No Diggity"));
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("03 - Ruede Hagelstein - Emergency (Original Mix).mp3", "Girls Just Want to Have Fun"));
        assertFalse("trois mots sur quatre, pas deux sur trois",
                AlbumCompletionWorker.fileNameAgreesWithTitle("Love Me Tender.mp3", "Love Me Do"));
        // Créneau de 22:49.
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("04 Lifeline (Steven Wilson Remix).mp3", "Lifeline"));
        assertFalse(AlbumCompletionWorker.fileNameAgreesWithTitle("14 - The Christmas Waltz (Alternate Take).mp3", "The Christmas Waltz"));
        assertFalse("même titre, autre artiste",
                AlbumCompletionWorker.fileNameAgrees("13 - Martin Solveig - My Love.mp3", "My Love", "Justin Timberlake feat. T.I."));
        assertFalse(AlbumCompletionWorker.fileNameAgrees("23 - Haiducii - I Love You More and More.mp3", "More and More", "Captain Hollywood Project"));
        assertFalse(AlbumCompletionWorker.fileNameAgrees("57 - Dj Trance - Stand by Me.mp3", "Adagio for Strings", "Tiësto"));
        assertTrue(AlbumCompletionWorker.fileNameAgrees(
                "J.J. Goldman - Jean-Jacques Goldman La collection 81-89 - 02 - Sans Un Mot.mp3", "Sans un mot", "Jean-Jacques Goldman"));
        assertTrue(AlbumCompletionWorker.fileNameAgrees(
                "Vitaa - J4m - 03 - Un peu de rêve (feat. Claudio Capeo).mp3", "Un peu de rêve", "Vitaa & Claudio Capeo"));
        assertTrue("pas d'artiste dans « 1957_092 »", AlbumCompletionWorker.fileNameAgrees(
                "1957_092 - Frankie Laine & The Easy Riders - Love Is A Golden Ring (96 M 2.30).mp3", "Love Is a Golden Ring", "Frankie Laine"));
        assertTrue(AlbumCompletionWorker.fileNameAgrees("11 - The Beach Boys - Surfin' Safari.mp3", "Surfin’ Safari", "The Beach Boys"));
        assertTrue(AlbumCompletionWorker.fileNameAgrees("097. Kris Kross - Jump.mp3", "Jump", "Kris Kross"));
        assertTrue("« Titre - Stereo »", AlbumCompletionWorker.fileNameAgrees("217 Breakaway - Stereo.mp3", "Break Away", "The Beach Boys"));
        assertTrue(AlbumCompletionWorker.fileNameAgrees("13 - White Christmas.mp3", "White Christmas", "Frank Sinatra"));
        // Un nom sans titre ne contredit rien.
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("07.mp3", "Sans moi"));
        assertTrue(AlbumCompletionWorker.fileNameAgreesWithTitle("Track 05.mp3", "Sans moi"));
    }

    @Test
    public void aRefusedCopyStaysInTheReserveAndTheNextGoodOneIsTaken() {
        Map<String, List<AlbumCompletionWorker.SurplusCopy>> reserve = new HashMap<>();
        FileEntry wrong = entry("La Zarra - Sans moi.mp3"), right = entry("Franglish - My Salsa (2).mp3");
        reserve.put("rec-salsa", new ArrayList<>(List.of(new AlbumCompletionWorker.SurplusCopy(wrong, "A"),
                new AlbumCompletionWorker.SurplusCopy(right, "A"))));
        List<FileEntry> refused = new ArrayList<>();
        assertSame(right, AlbumCompletionWorker.claimSurplus(reserve, "rec-salsa", "B", "My Salsa", refused::add));
        assertEquals(List.of(wrong), refused);
        assertNull(AlbumCompletionWorker.claimSurplus(reserve, "rec-salsa", "C", "My Salsa", null));
    }

    private static FileEntry lasting(String name, int sec) {
        FileEntry e = entry(name);
        e.current.durationSec = sec;
        return e;
    }

    @Test
    public void aReservedCopyOfAnotherLengthIsAnotherVersionAndIsNotGivenAway() {
        // Vu le 2026-12-07 : la version longue (4:47) donnée à « NRJ Summer Hits Only 2015 » (3:32), des clips à des compilations.
        Map<String, List<AlbumCompletionWorker.SurplusCopy>> reserve = new HashMap<>();
        FileEntry extended = lasting("01 Five More Hours (Extended).mp3", 287);
        FileEntry radio = lasting("Deorro x Chris Brown - Five More Hours.mp3", 214);
        reserve.put("rec-5mh", new ArrayList<>(List.of(new AlbumCompletionWorker.SurplusCopy(extended, "A"),
                new AlbumCompletionWorker.SurplusCopy(radio, "A"))));
        Map<FileEntry, AlbumCompletionWorker.Refusal> refused = new HashMap<>();
        assertSame(radio, AlbumCompletionWorker.claimSurplus(reserve, "rec-5mh", "NRJ", "Five More Hours", "Deorro x Chris Brown",
                212_000, refused::put));
        assertEquals(Map.of(extended, AlbumCompletionWorker.Refusal.LENGTH), refused);

        // Le clip (+53 s) non plus ; une durée de piste inconnue ou un écart de quelques secondes ne refusent rien.
        reserve.put("rec-desp", new ArrayList<>(List.of(new AlbumCompletionWorker.SurplusCopy(
                lasting("Luis Fonsi - Despacito ft. Daddy Yan 2.mp3", 282), "A"))));
        assertNull(AlbumCompletionWorker.claimSurplus(reserve, "rec-desp", "B", "Despacito", "Luis Fonsi", 229_000, null));
        assertEquals(1, reserve.get("rec-desp").size());
        assertEquals(282, AlbumCompletionWorker.durationSec(reserve.get("rec-desp").get(0).entry()));
        assertSame(reserve.get("rec-desp").get(0).entry(),
                AlbumCompletionWorker.claimSurplus(reserve, "rec-desp", "B", "Despacito", "Luis Fonsi", 0, null));
        // Piste sans durée sur la parution visée (vinyle « A3 » de Dutty Rock, vu le 2026-12-07) : la durée de l'enregistrement
        // identifié de la copie sert de référence.
        FileEntry video = lasting("01 Sean Paul - Like Glue  official V.mp3", 255);
        video.result = new TagInfo();
        video.result.mbDurationSec = 234;
        reserve.put("rec-glue", new ArrayList<>(List.of(new AlbumCompletionWorker.SurplusCopy(video, "A"))));
        assertNull(AlbumCompletionWorker.claimSurplus(reserve, "rec-glue", "B", "Like Glue", "Sean Paul", 0, null));
        video.result.mbDurationSec = 0;   // rien de connu des deux côtés : rien ne contredit
        assertSame(video, AlbumCompletionWorker.claimSurplus(reserve, "rec-glue", "B", "Like Glue", "Sean Paul", 0, null));
        reserve.put("rec-mp", new ArrayList<>(List.of(new AlbumCompletionWorker.SurplusCopy(lasting("03 Pancho & Lefty.mp3", 283), "A"))));
        assertSame(reserve.get("rec-mp").get(0).entry(),
                AlbumCompletionWorker.claimSurplus(reserve, "rec-mp", "B", "Pancho and Lefty", "Merle Haggard", 288_000, null));
    }
}
