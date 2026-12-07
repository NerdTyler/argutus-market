# ArgutusMarket 0.4.0 — BUILD NOTES

**What this is:** the FULL Divinity parity closure (Tyler's order, 2026-12-07). Every gap in
PARITY-AUDIT-0.3.2.md closed by adopting DivinityEconomy's behaviour as the default, EXCEPT
audit gaps 14/15 — Divinity's money-notification inbox (`/readmail`, `/clearmail`,
`/economynotifications`) — which Tyler explicitly ruled out ("except mail, keep our mail").
Argutus's §M17 mail is untouched. SPEC §M20 documents the closure and the corrections it
makes to §M13/§M15/§M19.

**Branch:** gord/market-040 (from 7603b9a, 0.3.2). NOT pushed, NOT deployed.

## Jars

| File | Version (plugin.yml) | sha256 |
|---|---|---|
| ArgutusMarket-0.4.0.jar | 0.4.0 (vanilla tree, Paper 26.3, JDK 25) | 31de71e134f336bad630f123590fa513dc265b84546c2430239dc008e82c5202 |
| ArgutusMarket-0.4.0-hybrid1.jar | 0.4.0-hybrid1 (hybrid tree, 1.21.1, JDK 21) | 2abd7f563c48f987418dd05525ee98fc7eb8245a8abdd76e463e9656e8130695 |

## Tests

Both trees: **230 tests, 0 failures** (191 pre-existing + 39 new). New suites:
SellAllListTest (7, incl. the `!dirt,stone` incident replay), ItemAliasesTest (4),
SearchOrderTest (4), DurabilityMathTest (5), VariantTokensTest (5), PlaceholderMathTest (4),
HelpIndexTest (4), ParityClosureTest (6: ban toggle + persistence, priced-sell cap slicing +
exact-total credit + zero-value refusal, variant import fold).

## Per-gap closure

1. Quantity-less forms default to 1 at all seven doors.
2. Buy-side max: free-space fill (items), max tradable XP (xpbuy).
3. /handvalue bare/max values the whole held stack.
4. /value defaults to 1 and prints buy AND sell.
5. /esell bare = 1 level; /esell max = all enchants on the held item; per-enchant max kept.
6. /esellall strips the whole inventory (Divinity scope; SPEC corrected).
7. /sellall comma form + whole-list `!` exclusion (logic/SellAllList, incident-tested).
8. /search Divinity order vocabulary + direction prefixes; unknown order errors.
9. All audit aliases registered (pay/transfer, hb, hs, val, materialinfo/minfo/iteminfo,
   handinfo, hv, es/eb/ev/ei/ehv, xps/xpb/expsell/expbuy/levelup/leveldown, bt/listbal,
   itemlist/itemslist/items/find, adjustbal, setcash/setbalance, clearcash, de, setquantity).
10. /esetvalue (esetprice), /esetstock (esetquantity) for enchant keys.
11. /banitem, /banenchant — persisted ALLOWED toggle (BAN_SET event, rebuild-replayed).
12. /reload, /save with Divinity's type argument. NOTE: registering `reload` shadows
    Bukkit's built-in /reload while the plugin is enabled — Divinity did the same.
13. Balance-admin self forms + console execution (console names a target, no confirm).
14/15. NOT BUILT — Tyler's ruling. Argutus mail (§M17) is its own design.
16. /ping → "Pong!".
17. /ehelp (de) — paged listing / entry / search over logic/HelpIndex.
18. %de_*% PlaceholderAPI expansion (softdepend; registered only when PAPI is present).
19. Potion-variant tokens as distinct book keys; import folds the live potions.yml table.
20. BOGGED_SPAWNER / BREEZE_SPAWNER as distinct keys; other spawners stay SPAWNER.
21. Divinity's alias tables bundled (material 26,087 / potion 10,984 / enchant 78 lines
    from the live files), canonical-first resolution everywhere; live Divinity files win
    when present; the Divinity import reloads them.
22. Sell rules per Divinity's live config (config `sell-rules.*`, defaults = live values):
    damage scaling on, named/lored refused, enchanted refused — one valued flow
    (SellInspector + judgeSellPriced/executeSellPriced) at the parity, legacy, sellall,
    and GUI-hub doors; sellall/hub report skipped counts.
23. /backupmarket buy/sell amounts route through AmountWords (max/all).
Cosmetics: baltop server-total + own-position lines; tab completion for max/all and the
search order words.

## Judgement calls (audit ambiguity, noted per the brief)

- Placeholder inflation: mean of current-quote/anchor ratio over the class (snapshot
  anchors for materials, reference-basis anchors for enchants); "1.0" with no data.
  Divinity's exact formula is not recoverable from the jar evidence.
- %de_*% world forms: Argutus has no per-world gates (I-4) — enabled worlds = all
  worlds, disabled = none, per-world = the global door.
- /reload /save types: Argutus keeps ONE book, so materials/enchants/potions/entities/
  experience all name the book; config names config.yml; all = both.
- Priced-sell confirm: the confirm echoes the typed amount word (the §M19 law) and keys
  on the judged priced quantity+total; execution re-values the consumed units and pays
  THAT total, so damage that changes between judge and execute can never overpay.
- Enchanted/named refusal precedence on a stack that is both: enchanted is reported
  first (Divinity's material-manager checks enchants before name/lore in its locale
  order as read from the audit).

## Deploy notes

- Drop-in replacement for 0.3.x on both servers; no data migration (the book gains a
  `banned-keys` list, absent-safe). PlaceholderAPI is already installed on both servers.
- The bundled alias resources add ~1.4 MB of text to the jar (the Divinity tables).
- lib/PlaceholderAPI.jar is a build-time system-scope dependency only (provided at
  runtime by the installed PlaceholderAPI plugin).
