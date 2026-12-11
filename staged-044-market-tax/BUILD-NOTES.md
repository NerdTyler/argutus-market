# ArgutusMarket 0.4.4 — faction purchase tax (§M24)

Tyler's orders, 2026-12-11 13:52 EST: "actor location tax does
still apply, add a tax to the market for factions?" / "if you
are in a faction you pay a small fee for the market purchases?"

## What it does

- Item BUYS while standing in a faction's claimed territory
  carry a fee ON TOP of the price, paid into that faction's
  treasury. Location tax, not membership: the claim owner
  where the buyer stands collects.
- Rate: flat `market-tax.purchase-percent`, default **2.0%**,
  every government; per-gov overrides in `market-tax.rates`.
  Anarchist collects 0 by doctrine unless explicitly listed.
  Wilderness = no fee.
- Fee = round(total × percent) to cents, half up. Buyer pays
  exactly price + fee (ONE withdrawal), faction receives
  exactly the fee. §M23 settlement total never includes it.
- Doors: `/market buy`, `/buy`, `/handbuy`, GUI hub — judge
  and execute both carry the tax context; confirm prompts,
  GUI confirm tile (with grand total), completion messages,
  insufficient-funds refusal, quote doors (`/market info`,
  `/information`, `/value`, `/search`), GUI headers and help
  text all name the fee where one applies.
- Collection failure (Factions gone mid-trade, treasury
  refused, collector unwired) refunds the fee to the buyer;
  purchase stands at bare price. Never blocked after money
  moved, never destroyed. Refund failure logs SEVERE.
- Records: trade log + TRADE_BUY receipt gain additive
  tax/tax-faction/tax-faction-name (receipt also tax-percent);
  delta/balance-after include the fee; rebuild replay
  reproduces the entry. Old readers/receipts unaffected.

## Named limits (deliberate)

- Sells, XP trades, enchant trades: untaxed (purchases only).
- OUTAGE backup-credit buys: untaxed — the fee is real coin
  and IOU credit must not mint it. Tax resumes on the
  real-money leg (MIRRORING modded, PROMOTED).
- Unit-quote placeholders: pre-tax book quote, as everywhere.
- No ArgutusFactions: fee never applies, market standalone
  exactly as before (reflective softdepend, retry transient
  absence, hard-cache only signature failure).
- Treasury leg unitary-aware (NPCs §82 pattern: fresh-apply,
  write-through) — fee collected on either server lands on
  the one shared faction record.

## Verification

- 285/285 tests BOTH trees (274 pre-existing + MarketTaxMathTest
  5 + PurchaseTaxTest 6), 0 failures/errors/skipped.
- Jars staged here; SHA256SUMS.txt beside them. plugin.yml
  versions 0.4.4 / 0.4.4-hybrid1 verified inside both jars.
- NOT deployed, NOT pushed. Gord verifies, then deploys
  empty-window.
