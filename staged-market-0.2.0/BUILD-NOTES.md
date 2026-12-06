# ArgutusMarket 0.2.0 — BUILD NOTES

**What this is:** two features on Tyler's orders of 2026-12-06 —
(1) the GUI market hub ("make it gui as well"), closing the last
parity delta with the NPCs built-in market, and (2) the Divinity
enchant market ("add the enchant market but leave the economy
mail"). Economy mail stays out: the Divinity-only gap list is now
**economy mail (`/readmail`, `/clearmail`) and `/ehelp` — the last
gap** (SPEC §M13, README updated to match).

**Verification (builder's own builds):** full suites green in
BOTH trees — **130/130** each (102 pre-existing + 28 new:
HubGridTest 13, HubGrid session 2, DivinityEconomyPortTest 4,
EnchantMarketTest 9). Vanilla tree: JDK 25 / paper-api 26.3;
hybrid tree: JDK 21 / paper-api 1.21.1. Sources identical across
trees except the plugin.yml version line, as always.

## The GUI hub (§M13)

Opens via `/backupmarket` with no args AND `/market gui`; every
text subcommand is unchanged. Layout, pagination, and click
mechanics live in the Bukkit-free `logic/HubGrid` (unit-tested);
`gui/MarketHub` only renders tiles and translates clicks;
`gui/HubSession` holds per-player view/page/arm state;
`gui/ChatPrompt` is the NPCs hub's chat-prompt discipline ported
(60s TTL, "cancel" bails, expiry swept, quit disarms) for custom
amounts.

### Old hub → new hub behaviour map

| NPCs built-in hub job | Argutus hub equivalent |
|---|---|
| Opens from the NPC hub's "Backup Market" tile | `/backupmarket` bare, or `/market gui` (no parent hub exists — the board's Back tile closes the inventory) |
| Balance header (gold ingot, slot 4): live mode names Divinity + real money; outage mode shows the ledger "Backup balance" | Same slot, same wording discipline, composed from the lifecycle state; gate-off adds a red "Trading is OFF (mirror mode) — browsing only" line in every state |
| Board entries: `tradeableKeys()` filtered to what this state trades, sorted, mimic-priced tiles | Same: the shared book's keys, `tradeableNow` filter, book quotes, sorted; XP and enchant keys excluded (their own tiles/views) |
| Item tile: material icon, stock, buy/sell quotes, click for quantities | Same, plus: an entry the platform cannot materialize renders as a **PAPER placeholder** with key + quotes and stays clickable (modded keys on the vanilla tree, a sister server's keys) |
| Quantity view: buy/sell ladders {1, 8, 32, 64, 256, 640}, custom amounts via chat prompt | Same ladder, same slots, same custom prompt |
| Quantity click **trades immediately** | **Deliberate divergence:** quantity click judges + arms; a confirm tile (slot 31) executes — the house two-step confirm law, per the build brief. Picking another quantity re-arms |
| Sell hand tile (hopper, slot 8) | Same slot; first click quotes in chat, second click executes (an arm, like `/sellall`'s confirm) |
| — (the NPCs hub had no sell-all tile) | **Sell all tile (chest, slot 7)**, added per the brief (Divinity parity): two-click arm on the judged manifest. Exclusions (`!<item>`) still need the `/sellall` text command — the tile says so |
| — | **XP tile (slot 0)** → XP view: points ladders + custom, same confirm discipline, through `judge/executeXp*` |
| — | **Enchant tile (slot 1)** → enchant view (§M15 below) |
| Paging arrows at 45/46, "Page X of Y" | Same slots and wording; paging math ported from the NPCs `GuiSteps` |
| Door gate: the hub refuses to open when the market's door is closed | Same: `gateError` is checked on every open |
| Trades ran through NPCs' §51 internals | Trades run through MarketService's judge/execute paths — same caps, same trade log, same event log |

Gate behaviour: with `market.trading-enabled` off, the hub opens
browse-only **by construction** — `HubGrid` renders no confirm
tile when the gate is off (test-pinned), and every trade click
(quantity, confirm, sell-hand, sell-all, strip-all) answers with
the mirror-mode refusal before any judging.

Title discipline: hub titles start with `§8Argutus Market`, which
does NOT prefix-match the NPCs hub's `§8Argutus Backup Market` —
the two hubs can coexist during the switchover with no click
cross-fire.

## The enchant market (§M15)

- **Port:** `DivinityEconomyPort` now also reads `enchants.yml`
  beside `materials.yml` — same tolerant parse, names bridged by
  lower-casing onto `enchant:<path>` keys. Priced and priceless
  variants are test-pinned (the hybrid server's priceless table
  parses to "no basis from Divinity", never an outage).
- **Book:** enchants are a distinct commodity class in the shared
  book under the `enchant:` key space — never colliding with item
  keys or the XP key; item surfaces (search, sellall, tab
  completion, the hub board) exclude them. As colon keys they price
  from the reference book: the host's basis refresh folds Divinity's
  live table in (Divinity wins where it prices; config/scrap fills
  the gaps; last-good kept across an outage), and the shadow curve
  shadow-learns from trade volume exactly like modded items.
- **Access class:** vanilla items' rule — while Divinity lives its
  own enchant desk answers (understudy collision rule);
  `enchantGateError` refuses here. The desk trades in OUTAGE
  (ledger) and PROMOTED (real money). The trading gate binds it.
- **Held-item model:** `/ebuy` adds levels to the held item,
  `/esell` strips them, `/esellall` strips everything, `/evalue`,
  `/einfo`, `/ehandvalue` quote. The service judges on
  (current level, max level) integers — Bukkit-free; callers
  apply/strip and restore on refusal in the items order. Enchanted
  books use stored enchants. Refusals are TOTAL for insufficient
  funds, not-on-item / too-few-levels, beyond-max, and book-stock
  shortfall; the daily sell cap slices as item sells do.
- **GUI:** the hub's enchant view — held-item summary header,
  paged per-level quotes, levels ladder {1, 2, 3, 4, 5} + custom,
  the same confirm tile, and a strip-all tile on the two-click arm.
- **Cross-server:** enchant prices live in the shared book;
  test-pinned (a buy on instance A moves instance B's quote after
  its read-path reload).
- Enchant trades emit the standard TRADE_BUY / TRADE_SELL events
  under their enchant keys, so the §M9 rebuild replays them as
  reference-class acts, exactly like modded items.

## Honest notes / awkward bits

- The enchant basis fold lives in `ArgutusMarket.refreshReferenceBasis`
  (plugin wiring, not unit-testable there); the fold itself
  (`MarketService.withEnchantBasis`) is unit-tested, and the
  last-good retention is three lines beside it.
- Divinity's `enchantAliases.yml` is NOT read: a Divinity name
  that lower-cases onto no registry enchant (e.g. a legacy alias)
  simply never resolves at the trade layer. Noted in SPEC §M15.
- The promoted-mode money legs follow the item executes exactly:
  through the EconomyPort (Vault) — in forever mode Vault IS this
  plugin, so the legs land on the live book. (An early draft of
  the enchant executes special-cased the store; corrected to the
  house pattern before staging.)
- The service's real XP signatures differ from the build brief's
  summary: there are no `xpBuyUnit`/`xpSellUnit` accessors (units
  come from `buyUnit`/`sellUnit` on the XP key) and
  `executeXpSellMoney` takes no key argument. The hub was written
  against the real signatures; no service change was needed.
- Enchant resolution uses Paper's `RegistryAccess` /
  `RegistryKey.ENCHANTMENT` — verified compiling and green on
  BOTH paper-api 1.21.1 (hybrid) and 26.3 (vanilla).
- The hub's sell-hand/sell-all/strip-all arms live in chat
  messages + the session arm (30s), not in a rendered confirm
  tile — the board never re-renders on those clicks, so the
  second click on the same tile is the confirm. This mirrors
  `/sellall`'s run-it-twice discipline.
