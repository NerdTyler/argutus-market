package com.argutus.market.economy;

import java.util.Map;
import java.util.UUID;

/**
 * The one-time import's reading seam (SPEC §M16, 0.3.0):
 * everything `/market import divinity` needs from a
 * DivinityEconomy data folder, behind an interface so the
 * import is testable against fixtures and the read count is
 * observable. This is the ONLY Divinity-reading surface left
 * in standalone mode, and it is reached only by the deliberate
 * admin import — never by a tick, a sweep, or a trade.
 */
public interface DivinityDataSource {

    /** Divinity's item table (canonical material name → entry), the materials.yml shape. */
    Map<String, EconomyPort.LiveEntry> materials();

    /** Divinity's enchant table (market enchant keys → entry), the enchants.yml shape. */
    Map<String, EconomyPort.LiveEntry> enchants();

    /** Player balances from Divinity's userdata, when that store is readable in YAML form. Empty when unreadable/absent. */
    Map<UUID, Double> balances();

    /** Whether the userdata store was present and readable (false = balances() is empty because there was nothing to read, not because nobody has money). */
    boolean balancesReadable();
}
