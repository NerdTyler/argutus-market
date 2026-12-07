# ArgutusMarket 0.3.2 — BUILD NOTES

**What this is:** the fix for a Divinity-parity gap found live
on 2026-12-06. A player ran `/sell COBBLESTONE max` and was
refused — "Amount must be a positive number." DivinityEconomy
accepted `max` (and `all`) as a sell amount; the §M5 parity
port parsed amounts as bare integers only. SPEC §M19 is the
design record. The change is confined to the parity command
layer plus one new pure logic class; no service, store, or
judge behaviour changes.

**Verification (builder's own builds):** full suites green in
BOTH trees — **191/191** each (186 pre-existing + 5 new:
AmountWordsTest 5). Vanilla tree: JDK 25 / paper-api
26.3.build.262-stable; hybrid tree: JDK 21 / paper-api
1.21.1-R0.1-SNAPSHOT. Sources byte-identical across trees
except the plugin.yml version line, as always. The built
jars' internal plugin.yml versions were inspected
(0.3.2 / 0.3.2-hybrid1). **Nothing in this staging was
deployed, pushed, or run against a live server.**

## The fix (§M19)

- **New pure parser `logic/AmountWords`.**
  `parse(String, int held)`: `max`/`all` (any case,
  surrounding space ignored) resolve to the held count;
  a number passes through untouched (negatives included —
  the callers refuse them, as before); anything else,
  including null, empty, decimals, and int overflow, is -1,
  the invalid marker the parity doors already refuse on.
  `isKeyword` exposes the word check.
- **`/sell <item> max|all`** (DivinityParityCommands.sell):
  resolved against `heldOf` — the same inventory count
  `doSell` already judges against.
- **`/handsell max|all`** (hand, sell side): resolved
  against the held count of the hand material.
- **`/xpsell max|all`** (xp, sell side): resolved against
  the player's total XP points — the same `xpOf` total the
  XP judge already reads. The existing judge stays a total
  refusal (no partial fills), including its per-trade
  maxQty cap: a pool over the cap gets the cap refusal, as
  a typed over-cap number does today.
- **`/esell <enchant> max|all` — VERDICT: the keyword
  APPLIES.** esell's amount is a count of levels of one
  enchant, judged against the levels of that enchant the
  held item carries (`EnchantItems.levelOf`) — a count
  against a held quantity, not a one-per-item door — so it
  resolves the same way, against that held level count.
  The path was reordered to resolve the enchant and the
  held item before parsing the amount (the word needs the
  held count); for combined-bad input the first refusal is
  now the unknown-enchant / empty-hand one instead of the
  levels one. `/esellall` already strips everything and
  needed no change.
- **Held = 0:** a keyword resolves to 0 and meets each
  door's existing qty <= 0 refusal ("Amount must be a
  positive number." / "Levels must be a positive number.")
  — never a sale of nothing.
- **Two-step confirm preserved, including its re-judge
  property.** The confirm still keys on the JUDGED
  quantity. The confirm echo on all four paths now repeats
  the amount AS TYPED (previously sell/handsell echoed the
  resolved number; xpsell/esell likewise), so re-running
  `/sell COBBLESTONE max` after the held count changed
  re-judges against the new count and re-arms with the new
  quantity instead of confirming the stale one. For typed
  numbers the echo is the same command as before.

## Deliberately untouched

- **The buy side.** `/buy`, `/handbuy`, `/ebuy`, `/xpbuy`
  stay numeric-only — a buy-max semantic (balance-capped?
  stock-capped?) is the owner's ruling, out of scope here.
  `buy COBBLESTONE max` keeps today's refusal.
- **`/sellall` / `/esellall`** — already all-of-it doors.
- **The `/backupmarket` surface** (MarketCommands) — its
  own `sell <item> <qty>` door still parses a bare quantity
  and refuses `max` the same way. It is the market's own
  §51 legacy door, not a Divinity name, and this change's
  scope was the four parity paths; flagged here as a known
  remaining seam for a follow-up call, not silently
  widened into this fix.
- All judges, caps, gates, and refusal texts are unchanged.
