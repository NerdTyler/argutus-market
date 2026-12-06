package com.argutus.market.store;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * PORT (ArgutusMarket 0.1.0): ArgutusNPCs' store.AtomicFiles,
 * unchanged but for the package.
 *
 * §39 (1.5.4, audit MED-8) — temp-file + atomic rename for every
 * store save, the house pattern (MC Bridge / Blockades AtomicFiles):
 * a crash or power loss mid-save can no longer tear the plugin's
 * only copy of its dataset; the live file is replaced in one rename
 * or not at all.
 */
public final class AtomicFiles {

    private AtomicFiles() {}

    public static void saveYaml(YamlConfiguration y, File file) throws IOException {
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        y.save(tmp);
        try {
            Files.move(tmp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
