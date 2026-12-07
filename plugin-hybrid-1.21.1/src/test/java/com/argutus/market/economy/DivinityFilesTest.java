package com.argutus.market.economy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The import's one deliberate read (§M16): DivinityFiles over
 * a fixture data folder — tables through the port's tolerant
 * parses, balances from userdata YAML, and an honest
 * "not readable" when userdata is not YAML-shaped.
 */
class DivinityFilesTest {
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TempDir File root;

    private File fixture(boolean withUserdata) throws Exception {
        File dir = new File(root, "DivinityEconomy");
        assertTrue(dir.mkdirs());
        Files.writeString(new File(dir, "materials.yml").toPath(), """
                DIAMOND:
                  ALLOWED: true
                  QUANTITY: 100
                  PRICE: 42.5
                  ELASTICITY: 0.5
                OAK_LOG:
                  ALLOWED: true
                  QUANTITY: 1000
                  PRICE: 1.25
                  ELASTICITY: 0.5
                """);
        Files.writeString(new File(dir, "enchants.yml").toPath(), """
                SHARPNESS:
                  ALLOWED: true
                  QUANTITY: 40
                  PRICE: 120.0
                  ELASTICITY: 0.8
                """);
        if (withUserdata) {
            File ud = new File(dir, "userdata");
            assertTrue(ud.mkdirs());
            Files.writeString(new File(ud, A + ".yml").toPath(), "balance: 500.25\n");
            Files.writeString(new File(ud, B + ".yml").toPath(), "economy:\n  money: 200.0\n");
            Files.writeString(new File(ud, "not-a-player.yml").toPath(), "balance: 999.0\n");
        }
        return dir;
    }

    @Test
    void readsTablesAndBalances() throws Exception {
        DivinityFiles files = new DivinityFiles(fixture(true));
        assertEquals(42.5, files.materials().get("DIAMOND").price());
        assertEquals(1.25, files.materials().get("OAK_LOG").price());
        assertEquals(120.0, files.enchants().get("enchant:sharpness").price());
        assertTrue(files.balancesReadable());
        assertEquals(2, files.balances().size());
        assertEquals(500.25, files.balances().get(A));
        assertEquals(200.0, files.balances().get(B));
    }

    @Test
    void missingUserdataReadsAsNotReadable() throws Exception {
        DivinityFiles files = new DivinityFiles(fixture(false));
        assertFalse(files.balancesReadable());
        assertTrue(files.balances().isEmpty());
        // The tables still read — a prices-only import is a real outcome, reported as such.
        assertEquals(2, files.materials().size());
    }

    @Test
    void absentFolderReadsEmpty() {
        DivinityFiles files = new DivinityFiles(new File(root, "nope"));
        assertTrue(files.materials().isEmpty());
        assertTrue(files.enchants().isEmpty());
        assertTrue(files.balances().isEmpty());
        assertFalse(files.balancesReadable());
    }
}
