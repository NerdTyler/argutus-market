# ArgutusMarket 0.4.2 — BUILD NOTES

Branch `gord/market-042` from `3cb90d2` (0.4.1). Not pushed, not deployed, no live-server contact.
House recipe: Maven 3.9.11 offline, JDK 25 (vanilla tree) / JDK 21 (hybrid tree).
**Tests: 260/260 in BOTH trees** (243 pre-existing + 8 new `DailySellCapScopeTest` + 9 new `ItemResolveTest`).

## Part 1 — the daily sell cap's scope (§M22)

Tyler hit it live 2026-12-07 02:19 EST: a standalone `/sellall`, then `/sell` refused
"Daily sell cap reached (400 credit/day)."

**Root cause.** `backup-market.daily-sell-cap: 400` is the §51 OUTAGE brake — it bounds the
backup-credit (IOU) a player can earn per day while sales settle in ledger credit. But every
sell judge applied the headroom check regardless of the money leg, and every sell execute fed
the sold-today counter regardless of the money leg, so real-money selling in standalone/
PROMOTED filled the counter and then got sliced/refused by an outage-only brake.
DivinityEconomy has no daily sell cap at all — a parity defect as well as a scope leak.

**The fix — one shared helper, every site gated through it.**
`MarketService.dailySellCapHeadroom(player, day)` is now the ONLY road to the cap: it returns
the §51 headroom for a backup-credit sale (state OUTAGE) and `Double.POSITIVE_INFINITY` for a
real-money sale (every other state). Sites gated:

| Site | Before | After |
|---|---|---|
| `judgeSell` (items) | headroom applied always | via helper |
| `judgeSellPriced` (priced items) | headroom applied always | via helper |
| `judgeXpSell` (XP) | judge already gated on `!realMoneyLeg()`; now expressed through the same helper (all-or-nothing refusal text unchanged) | via helper |
| `judgeEnchantSell` (enchants) | headroom applied always | via helper |
| `executeSellPriced` (backs `executeSellMoney` too) | `addSoldToday` unconditional | `if (!real)` |
| `executeXpSellMoney` | `addSoldToday` unconditional | `if (!real)` |
| `executeEnchantSellMoney` | `addSoldToday` unconditional | `if (!real)` |

Backup-credit behaviour is byte-identical: same slicing, same refusal messages (including the
XP all-or-nothing wording). Real-money sales show no cap behaviour at all and leave the
counter untouched — including in the persisted store an outage day would inherit, and in the
event log (real-money TRADE_SELL events now record the unchanged sold-today-after, so
`MarketRebuild` replay stays exact). The cap was NOT removed and NOT raised; no other limit
was touched. The `daily-sell-cap` config comment now states the scope plainly.

**One pre-existing test corrected.** `ParityClosureTest.pricedSellSlicesAtTheDailyCapProportionally`
(0.4.0) asserted the slicing in MIRRORING — a real-money leg — i.e. it enshrined the leak.
It now runs the identical proportional-slicing assertions in OUTAGE, where the cap legitimately
applies, with a §M22 comment. All other pre-existing tests pass unmodified.

## Part 2 — bare-path item resolution (§M22b, Tyler's scope addition 02:23)

"Make it so you don't need to put the prefix name, but you can if you want."

**New pure seam `logic/ItemResolve`.** Precedence, as ordered and pinned by tests:
**full key > alias table > bare path**. The alias table outranks the bare path because a
curated mapping is an explicit statement about a spelling while a bare path is a guess from
the registry — a mod registering `somemod:totem` must not hijack Divinity's alias
`totem` → TOTEM_OF_UNDYING.

- Bare-path match: the candidate set is the book's tradeable keys (the doors pass it minus the
  XP and enchant keys — other desks' items); a key matches when its path segment (after the
  colon) equals the token, case-insensitively, with spaces and underscores treated as
  equivalent separators (Divinity's alias grammar is spaceless, registry paths underscored).
- Exactly one candidate → resolves. Multiple → AMBIGUOUS: the door refuses with
  "‹token› is ambiguous — did you mean X or Y? Type the full name." — never a silent pick.
  Zero → today's unknown-item refusal, unchanged.
- Doors wired through the seam (both command classes): /buy, /sell, /value, /information,
  /setvalue, /setstock, /banitem, and /backupmarket price|buy|sell. In /sellall, an ambiguous
  token in EITHER list stops the whole sale with the candidates named (in an exclusion list a
  silent miss would fail to protect the item — GAP-7's lesson, one level up); unambiguous
  tokens flow through the existing `SellAllList` parse unchanged.
- Completion: both tab completers now suggest a key when the typed prefix matches the full
  key OR its path segment (via `ItemResolve.completes`); the inserted suggestion is always the
  FULL key, and each key is visited once — no duplicates.
- Vanilla keys are unaffected: no colon, path = whole name, and step 1 claims every real one.

**Deliberately untouched, with reasons.** /search (its needle is a substring filter over full
keys, which already subsumes path matching — "gear" is a substring of "neomod:gear"); the GUI
hub (parses no typed item names — it renders the book as a grid); the `%de_*%` placeholder
resolver (an operator-config surface, not a player door); the enchant doors (they take enchant
names via `enchantKeyOf`, not item keys).

## Version carriers

plugin.yml + pom: 0.4.2 (vanilla) / 0.4.2-hybrid1 (hybrid). SPEC.md gained §M22 + §M22b.
Trees are source-identical except the plugin.yml version line.
