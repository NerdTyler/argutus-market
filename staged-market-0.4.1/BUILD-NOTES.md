# ArgutusMarket 0.4.1 — BUILD NOTES

**What this is:** the modded-item registry scan (Tyler's order, 2026-12-07 00:20: "looks like
market didnt account for the mods on the one server and the items, can you have it run a script
of the mod items on command or when the server launches? that basically checks for all items
that are not vanilla, and then adds them to the market for that server"). The book was seeded
from DivinityEconomy's vanilla tables, so every modded item on the hybrid server stood in no
book entry. The scan gives each missing one a real entry. SPEC §M21 documents it.

**Branch:** gord/market-041 (from 6555b45, 0.4.0). NOT pushed, NOT deployed.

## Jars

| File | Version (plugin.yml) | sha256 |
|---|---|---|
| ArgutusMarket-0.4.1.jar | 0.4.1 (vanilla tree, Paper 26.3, JDK 25) | 333bde205248822d3e5ba0c243a04a066d7338273eee72c7edb268dd3291bd1a |
| ArgutusMarket-0.4.1-hybrid1.jar | 0.4.1-hybrid1 (hybrid tree, 1.21.1, JDK 21) | b6ca3ab62f57df1976ae735dc06c2ec48e6e5e41acd2d72572627d3a2e9c2bbc |

## Tests

Both trees: **243 tests, 0 failures** (230 pre-existing stay green + 13 new):
ModScanMathTest (7 — vanilla-only input adds nothing, modded keys added, already-priced skipped,
banned skipped, variant-token duplicate skipped, sorted/deduplicated output, null-safety) and
ModdedScanTest (6 — seeds land at the seed price and price immediately, idempotence +
never-overwrite against an operator table price, ban set respected, vanilla registry adds
nothing and writes no event, the MODDED_SCAN event replays the seeds exactly into a fresh
store, seeds survive a save/load round trip).

## How it works

- **Pure seam** `logic/ModScanMath.keysToAdd(registryKeys, bookKeys, bannedKeys)`: canonicalises
  through ItemKeys; keeps only keys still carrying a non-minecraft namespace; drops keys already
  in the book, banned keys, and variant-token duplicates (a candidate whose path is a §M20
  variant token the book already carries, e.g. a mod-registered BOGGED_SPAWNER vs the book's
  BOGGED_SPAWNER token). Sorted, duplicate-free output — idempotent by construction.
- **The act** `MarketService.scanModdedItems(actor, registryKeys, seedPrice, now)`: seeds each
  missing key into the book's new persisted **scanned basis** (`scanned-basis` in
  market-book.yml) at config `market.modded-seed-price` (default 1.0, the §51.7 scrap
  precedent), with the reference book's standard seed stock (100) and elasticity (0.5) — from
  the seed on, entries price through the same anchored mimic curve as reference entries.
  Basis precedence: admin override → imported Divinity basis → config reference table →
  scanned basis → flat default. The store's `addScannedEntries` is putIfAbsent (never
  overwrites) and is the same operation the rebuild's new MODDED_SCAN replay applies. A run
  that adds entries saves the book and writes ONE hash-chained MODDED_SCAN event (actor,
  added count, seed price, entries table); a no-op run writes no event. Relay sync (§M16)
  applies the event on the sister instance through the same rebuild code path, so a scan on
  one server seeds both books.
- **Command** `/market scan`: `argutusmarket.admin`, player or console, ungated by lifecycle
  state. Announces the added count plus up to 10 example keys and "and N more"; a second run
  adds 0 and says so.
- **Startup leg**: config `market.scan-modded-on-startup` (default TRUE — Tyler asked for the
  launch behaviour). The host gathers registry keys from the Material table (every `isItem()`
  material's registry key). On Mohist/Youer, onEnable runs after mod registration, so the
  registry is complete when the scan walks it. The scan is wrapped: an exception logs a warning
  and the plugin still enables. Boot-log line (emitted even when 0, so the launch behaviour is
  visible in the boot log):

  ```
  ArgutusMarket: modded-item scan (startup): <N> new modded item(s) seeded into the book at <seed> — the book now holds <M> tradeable keys.
  ```

  On a vanilla server every registry key is minecraft:-namespaced, so the scan provably adds 0.

## Config (new keys, both trees)

- `market.modded-seed-price: 1.0` — the price scan-seeded entries land at.
- `market.scan-modded-on-startup: true` — the launch leg's switch.

Existing live configs gain the keys' defaults when absent (the code reads with the same
defaults), so no config migration is required to deploy; adding the keys explicitly is
optional operator documentation.

## Export / hook verification (brief point 5 — read, not assumed)

Every book-driven surface — /buy, /sell, the GUI hub, /search, the price feed, the
PlaceholderAPI expansion — already reads `store.tradeableKeys()` + `service.bookQuote(...)`,
and scanned keys join `tradeableKeys()`, so the new entries are reachable everywhere with NO
door changes and NO special-casing. The Divinity-format export iterates the same
`tradeableKeys()` on the snapshot cadence; its materials table remains vanilla-only by its
documented §M16 design (Divinity's format is a vanilla-material table — reference-book modded
keys were never exported either), so scanned entries do not land in materials.yml, and the
NPCs price hook — which prices vanilla work from that file and modded work through its own
§51.7 reference basis — is unaffected, exactly as before. Entries land in the shared book;
on the vanilla server the new keys are inert (the items cannot be held there) — the accepted
shape per Tyler's "for that server" framing.

## Deploy shape (when ordered)

Drop-in jar replacement on both servers, no config or data migration: the first boot's
startup scan seeds the hybrid server's modded items (one boot-log line reports the count);
the vanilla server's scan adds 0. `/market scan` re-runs it on demand after any future mod
addition.
