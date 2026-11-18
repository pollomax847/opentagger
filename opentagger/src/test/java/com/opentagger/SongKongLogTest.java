package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.opentagger.SongKongLog.Entry;
import com.opentagger.SongKongLog.Kind;
import com.opentagger.SongKongLog.Run;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.Test;

/** Lecture des journaux de SongKong : formats recopiés des vrais rapports de SongKong 12.10 (Reports/…_errors.html et
 *  local_reports.html, 2026-11-18). */
public class SongKongLogTest {

    private static String entry(String level, String time, String msg) {
        return "<div class=\"alert alert-" + level + " log-entry\" role=\"alert\"><h5 class=\"alert-heading\">" + time
                + "</h5><p>" + msg + "</p></div>";
    }

    private static Entry one(String level, String msg) {
        List<Entry> es = SongKongLog.parseJournal("<div><div>" + entry(level, "2026 Nov 10 00:28:29", msg) + "</div></div>");
        assertEquals(1, es.size());
        return es.get(0);
    }

    @Test public void matchedFolderKeepsPathScoreAndLink() {
        Entry e = one("success", "<b>1</b> morceaux dans le dossier <b>/mnt/MyBook/itunes/Music/(mc Sar &amp;) the Real McCoy/On the Move! (1990)</b>"
                + " ont été associés à <a href='https://musicbrainz.org/release/1c9108f9-e061-41cd-9bf9-75a3af0f9cba'>1c9108f9-e061-41cd-9bf9-75a3af0f9cba</a>"
                + " intitulé <b>On the Move!</b> de <b>Real McCoy</b> avec un score de <b>69</b>");
        assertEquals(Kind.MATCHED, e.kind());
        assertEquals("/mnt/MyBook/itunes/Music/(mc Sar &) the Real McCoy/On the Move! (1990)", e.path());
        assertEquals("1 morceau(x) → « On the Move! » de Real McCoy", e.detail());
        assertEquals(Integer.valueOf(69), e.score());
        assertEquals("https://musicbrainz.org/release/1c9108f9-e061-41cd-9bf9-75a3af0f9cba", e.link());
        assertEquals(LocalDateTime.of(2026, 11, 10, 0, 28, 29), e.time());
    }

    @Test public void rejectedAlbumUsesTheBoldPathEvenWithColonsInside() {
        Entry e = one("warning", "Pour <b>/mnt/MyBook/itunes/Music/$quib/Micros : live</b> : La correspondance avec <b>3150854</b>"
                + " ayant pour titre <b>Micro Macro</b> a été rejetée car <b>8</b> morceaux ont une durée qui ne correspond pas aux durées de l&#x27;édition");
        assertEquals(Kind.REJECTED, e.kind());
        assertEquals("/mnt/MyBook/itunes/Music/$quib/Micros : live", e.path());
        assertEquals("« Micro Macro » écarté : 8 morceaux ont une durée qui ne correspond pas aux durées de l'édition", e.detail());

        Entry none = one("warning", "Pour <b>/mnt/M/$quib/Micros</b> : La correspondance avec <b>21497620</b> ayant pour titre <b>Αίσθησησμηχανή</b> n&#x27;a trouvé aucune correspondance");
        assertEquals(Kind.REJECTED, none.kind());
        assertEquals("« Αίσθησησμηχανή » écarté : aucune piste ne correspond", none.detail());
    }

    @Test public void lowTrackScoreRejectionAndDiscogsUpdate() {
        Entry r = one("info", "Correspondance rejetée pour <b>2</b> morceaux dans le dossier <b>/mnt/M/Singles/Sting</b> avec "
                + "<a href='https://musicbrainz.org/release/68e46cdc-b91d-4cbb-b18c-165f6771828f'>68e46cdc</a> intitulé <b>Stinge</b> de <b>Hello Mary</b>"
                + " car le score moyen des pistes (27) est trop faible");
        assertEquals(Kind.REJECTED, r.kind());
        assertEquals("/mnt/M/Singles/Sting", r.path());
        assertEquals("« Stinge » de Hello Mary écarté pour 2 morceau(x) : le score moyen des pistes (27) est trop faible", r.detail());
        Entry d = one("success", "Mise à jour de <b>6</b> morceaux dans le dossier <b>/mnt/M/Aldebert/Enfantillages 4</b> vers la publication Discogs liée "
                + "<a href='https://discogs.com/release/20134492'>20134492</a> avec le titre <b>Enfantillages 4 CD2</b> de <b>Aldebert</b>");
        assertEquals(Kind.MATCHED, d.kind());
        assertEquals("/mnt/M/Aldebert/Enfantillages 4", d.path());
        assertEquals("https://discogs.com/release/20134492", d.link());
        assertEquals("6 morceau(x) → « Enfantillages 4 CD2 » de Aldebert (Discogs)", d.detail());
        Entry prev = one("success", "<b>4</b> morceaux dans le dossier <b>/h/Musique/Non_Reconnus</b> ont été mis à jour vers la version précédemment associée "
                + "<a href='https://musicbrainz.org/release/d5a9dd81-95f6-451f-8703-d82b3d05663c'>d5a9dd81</a> intitulée <b>Straight From the Heart</b>");
        assertEquals(Kind.MATCHED, prev.kind());
        assertEquals("4 morceau(x) → « Straight From the Heart » (album déjà associé avant)", prev.detail());
    }

    @Test public void unreadableFileGivesTheFileAndTheReason() {
        Entry e = one("warning", "Warning:Impossible de récupérer un ID acoustique pour la morceau 80,545 fichier "
                + "/mnt/Toshiba/Musique/1 fille et 4 types (2003)/13 - Celine Dion - Valse adieu.flac car ERROR: Error reading from the audio source (Invalid data found when processing input)");
        assertEquals(Kind.UNREADABLE, e.kind());
        assertEquals("/mnt/Toshiba/Musique/1 fille et 4 types (2003)/13 - Celine Dion - Valse adieu.flac", e.path());
        assertTrue(e.detail(), e.detail().contains("Error reading from the audio source"));
    }

    @Test public void deletedDuplicateAndMoves() {
        Entry del = one("info", "Delete:/mnt/Toshiba/Musique/Enya/A Day Without Rain (2000)/Enya - A Day Without Rain - 03 - Only Time.mp3");
        assertEquals(Kind.DELETED, del.kind());
        assertEquals("/mnt/Toshiba/Musique/Enya/A Day Without Rain (2000)/Enya - A Day Without Rain - 03 - Only Time.mp3", del.path());

        // « vers » dans le nom du dossier source : la coupure se fait sur le dernier « vers /… »
        Entry copy = one("info", "Copie de /mnt/T/Music/Voyage vers l'Est/cover.jpg vers /mnt/T/Musique/Voyage vers l'Est");
        assertEquals(Kind.MOVED, copy.kind());
        assertEquals("/mnt/T/Music/Voyage vers l'Est/cover.jpg", copy.path());
        assertEquals("Copié vers /mnt/T/Musique/Voyage vers l'Est", copy.detail());

        Entry conflict = one("warning", "Warning:Le nouveau nom du fichier est entré en conflit, renommé à nouveau de /mnt/T/Music/a.mp3 à /mnt/T/Musique/_Non reconnus/12 - a (1).mp3");
        assertEquals(Kind.MOVED, conflict.kind());
        assertEquals("/mnt/T/Music/a.mp3", conflict.path());

        Entry empty = one("info", "Deleting Empty subfolder:/mnt/Toshiba/Musique/Afro Lofi Guy/Chill (2024)");
        assertEquals(Kind.MOVED, empty.kind());
        assertEquals("/mnt/Toshiba/Musique/Afro Lofi Guy/Chill (2024)", empty.path());
    }

    @Test public void songKongErrors() {
        Entry bare = one("danger", "/mnt/Toshiba/Music/Aaliyah/Aaliyah (2001)");
        assertEquals(Kind.ERROR, bare.kind());
        assertEquals("/mnt/Toshiba/Music/Aaliyah/Aaliyah (2001)", bare.path());

        Entry db = one("danger", "Impossible denregistrer les modifications : {0}");
        assertEquals(Kind.ERROR, db.kind());
        assertNull(db.path());
        assertEquals("Impossible denregistrer les modifications : {0}", db.detail());

        Entry mb = one("danger", "Unable to match song to MusicBrainz:/mnt/M/2RocK &amp; Zarex/Hammer Blow/77 - Hammer Blow.mp3:could not execute statement");
        assertEquals(Kind.ERROR, mb.kind());
        assertEquals("/mnt/M/2RocK & Zarex/Hammer Blow/77 - Hammer Blow.mp3", mb.path());
        assertEquals("Recherche MusicBrainz impossible pour ce morceau : could not execute statement", mb.detail());

        Entry nf = one("danger", "Unable to read file from filesystem:/mnt/M/GCM/03 - Je dors.mp3 Unable to find:/mnt/M/GCM/03 - Je dors.mp3");
        assertEquals("/mnt/M/GCM/03 - Je dors.mp3", nf.path());

        Entry comma = one("warning", "Pour /mnt/M/Singles/David Guetta, il y a trop de morceaux (1) sur le disque 1 pour l’édition 15362876");
        assertEquals("/mnt/M/Singles/David Guetta", comma.path());
        assertTrue(comma.detail().startsWith("Il y a trop de morceaux"));

        Entry other = one("warning", "Warning:WikipediaCannotRetrieve5:https://commons.wikimedia.org/wiki/File:Deadmau5_head_on.jpg");
        assertEquals(Kind.OTHER, other.kind());
        assertNull(other.path());
    }

    @Test public void indexRowsAndUnknownTimes() {
        String html = "<table><tr><th>Nom du rapport</th><th>Le dossier sélectionné</th></tr>"
                + "<tr class=\"alert alert-warning\" role=\"alert\"><td><a target=\"_report\" href=\"DeleteDuplicatesReport00155/DeleteDuplicatesReport00155.html?init=1\" class=\"alert-link\">DeleteDuplicatesReport00155</a></td>"
                + "<td>/mnt/Toshiba/Musique</td><td>2026 Nov 12 12:56:21</td><td>2026 Nov 12 20:06:02</td><td>7:09:41</td><td>No</td><td>91690</td>"
                + "<td>-</td><td>-</td><td>-</td><td>-</td><td>-</td><td>-</td><td>35</td><td>35</td></tr>"
                + "<tr class=\"alert alert-success\" role=\"alert\"><td><a href=\"FixSongsReport00150/FixSongsReport00150.html?init=1\">FixSongsReport00150</a></td>"
                + "<td>/mnt/MyBook/itunes/Music/&#x27;Til_Tuesday</td><td>2026 Sep 9 22:03:29</td><td>2026 Sep 9 22:03:48</td><td>0:00:19</td><td>Yes</td><td>1</td>"
                + "<td>1</td><td>1</td><td>1</td><td>0</td><td>1</td><td>1</td><td>-</td><td>-</td></tr></table>";
        List<Run> runs = SongKongLog.parseIndex(html, Paths.get("/r"));
        assertEquals(2, runs.size());
        Run d = runs.get(0);
        assertEquals("DeleteDuplicatesReport00155", d.name());
        assertEquals("DeleteDuplicates", d.task());
        assertEquals("Supprimer les doublons", d.taskLabel());
        assertEquals("/mnt/Toshiba/Musique", d.folder());
        assertEquals(LocalDateTime.of(2026, 11, 12, 20, 6, 2), d.end());
        assertEquals("35", d.deleted());
        assertEquals(Paths.get("/r/DeleteDuplicatesReport00155/DeleteDuplicatesReport00155_errors.html"), d.journal());
        Run f = runs.get(1);
        assertEquals("/mnt/MyBook/itunes/Music/'Til_Tuesday", f.folder());
        assertEquals(LocalDateTime.of(2026, 9, 9, 22, 3, 29), f.start());
        assertTrue(f.preview());
        assertNull(SongKongLog.parseTime("pas une date"));
    }

    @Test public void runsReadsIndexThenLeftoverReportsAndTheirJournal() throws Exception {
        Path sk = Files.createTempDirectory("songkong");
        Path reports = Files.createDirectories(sk.resolve("Reports"));
        Files.writeString(reports.resolve("local_reports.html"), "<table><tr><td><a href=\"x\">FixSongsReport00002</a></td><td>/a</td>"
                + "<td>2026 Nov 1 10:00:00</td><td>2026 Nov 1 11:00:00</td><td>1:00:00</td><td>No</td><td>3</td></tr></table>", StandardCharsets.UTF_8);
        Path fix = Files.createDirectories(reports.resolve("FixSongsReport00002"));
        Files.writeString(fix.resolve("FixSongsReport00002_errors.html"),
                entry("info", "2026 Nov 1 10:30:00", "Delete:/a/b.mp3") + entry("danger", "2026 Nov 1 10:31:00", "could not execute batch"),
                StandardCharsets.UTF_8);
        // Tâche d'avant une remise à neuf de la base de SongKong : absente de l'index, dossier lu en tête de son rapport
        Path old = Files.createDirectories(reports.resolve("RenameFilesReport00001"));
        Files.writeString(old.resolve("RenameFilesReport00001.html"), "<ul><li>Le dossier sélectionné:<b>/home/x/Musique</b></li></ul>", StandardCharsets.UTF_8);
        Files.createDirectories(reports.resolve("style"));

        List<Run> runs = SongKongLog.runs(sk);
        assertEquals(2, runs.size());
        Run listed = runs.stream().filter(r -> r.name().equals("FixSongsReport00002")).findFirst().orElseThrow();
        Run leftover = runs.stream().filter(r -> r.name().equals("RenameFilesReport00001")).findFirst().orElseThrow();
        assertEquals("", leftover.folder());
        assertEquals("/home/x/Musique", SongKongLog.withFolders(runs).stream()
                .filter(r -> r.name().equals("RenameFilesReport00001")).findFirst().orElseThrow().folder());

        List<Entry> es = SongKongLog.journal(listed);
        assertEquals(2, es.size());
        assertEquals(Kind.DELETED, es.get(0).kind());
        assertEquals(Kind.ERROR, es.get(1).kind());
        assertTrue(SongKongLog.journal(leftover).isEmpty());   // pas de journal : liste vide, pas d'erreur
        assertTrue(SongKongLog.runs(sk.resolve("absent")).isEmpty());
    }
}
