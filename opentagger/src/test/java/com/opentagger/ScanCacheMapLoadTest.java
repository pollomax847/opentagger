package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** Une lecture du scan_cache qui échoue ne doit pas passer pour un cache vide : vu en direct le 2026-12-05, une connexion
 *  fermée par un scan de dossier absent laissait 0 entrée en mémoire pour 552 562 en base, et tous les fichiers de la
 *  bibliothèque étaient relus sur le disque. Base du dossier de test (-Duser.home), jamais celle de l'utilisateur. */
public class ScanCacheMapLoadTest {

    @Test public void aFailedLoadIsNullNotEmpty() {
        String path = "/tmp/ot-test/scan-cache-map.mp3";
        MetadataCache c = new MetadataCache();
        TagInfo ti = new TagInfo();
        ti.title = "Titre";
        c.putScanCache(path, 11, 22, ti);
        java.util.Map<String, MetadataCache.ScanCacheEntry> map = c.loadScanCacheMap();
        assertNotNull(map);
        assertEquals("Titre", map.get(path).tagInfo().title);
        c.close();
        assertNull(c.loadScanCacheMap());
    }
}
