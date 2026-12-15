package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import java.util.Map;
import org.junit.Test;

/** Identifiants remis dans leur forme officielle (casse abîmée par le correcteur de majuscules de SongKong, 2026-12-15). */
public class IdCaseTest {

    private static final String FP_OK = "AQADtEmUSEmUREkiJYmkJImSJIuSJImSJImSJImSJImSJImS";

    @Test public void capitalisedIdentifiersFromTheRealLibraryAreLowercased() {
        TagInfo t = new TagInfo();
        t.releaseMbid = "Ae605918-508e-4efc-9e71-Bd61833be205";
        t.artistMbid = "70248960-Cb53-4ea4-943a-Edb18f7d336f;Ae605918-508e-4efc-9e71-Bd61833be205";
        t.recordingMbid = "8a281a32-0000-4000-8000-000000000001";   // déjà correct : pas touché
        t.isrc = "Ussm11306944";
        t.language = "Eng";
        t.country = "Xw";
        Map<String, String> f = IdCase.fixes(t);
        assertEquals("ae605918-508e-4efc-9e71-bd61833be205", f.get("releaseMbid"));
        assertEquals("70248960-cb53-4ea4-943a-edb18f7d336f;ae605918-508e-4efc-9e71-bd61833be205", f.get("artistMbid"));
        assertFalse(f.containsKey("recordingMbid"));
        assertEquals("USSM11306944", f.get("isrc"));
        assertEquals("eng", f.get("language"));
        assertEquals("XW", f.get("country"));
        assertEquals("Ae605918-508e-4efc-9e71-Bd61833be205", t.releaseMbid);   // fixes() ne modifie rien

        assertEquals(5, IdCase.normalize(t));
        assertEquals("ae605918-508e-4efc-9e71-bd61833be205", t.releaseMbid);
        assertTrue(IdCase.fixes(t).isEmpty());
    }

    @Test public void valuesThatAreNotIdentifiersAreLeftAlone() {
        TagInfo t = new TagInfo();
        t.releaseMbid = "Pas Un Identifiant";
        t.language = "French";
        t.country = "Europe";
        t.isrc = "Inconnu";
        assertTrue(IdCase.fixes(t).isEmpty());
    }

    @Test public void aFingerprintDamagedByTheCapitalizerIsRemovedNotKept() {
        assertFalse(IdCase.fingerprintDamaged(FP_OK));
        assertFalse(IdCase.fingerprintDamaged("Aq"));
        assertFalse(IdCase.fingerprintDamaged(null));
        String damaged = "Aqadtemuseemureekijyykjimsjiusjimsjimsjimsjimsjims";
        assertTrue(IdCase.fingerprintDamaged(damaged));
        TagInfo t = new TagInfo();
        t.acoustidFingerprint = damaged;
        assertEquals("", IdCase.fixes(t).get("acoustidFingerprint"));
        t.acoustidFingerprint = FP_OK;
        assertTrue(IdCase.fixes(t).isEmpty());
    }

    @Test public void everyListedFieldExists() {
        TagInfo t = new TagInfo();
        for (String f : IdCase.UUID_FIELDS) IdCase.set(t, f, "");
    }
}
