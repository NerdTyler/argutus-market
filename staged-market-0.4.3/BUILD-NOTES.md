# ArgutusMarket 0.4.3 — BUILD NOTES

Branch `gord/market-mint-fix` from `9923d2a` (0.4.2). Not pushed, not deployed, no live-server contact.
House recipe: Maven 3.9.11 offline, JDK 25 (vanilla tree) / JDK 21 (hybrid tree), Maven run inside each tree.
**Tests: 274/274 in BOTH trees** (260 pre-existing + 5 new `PriceMathTest` integral tests + 9 new
`MintFixConservationTest` acceptance tests; 9 pre-existing assertions updated — see "Suite changes" below).

## The bug (audit B1, CRITICAL — fixed by this build)

Standalone mode (the shipped default) settled every trade's whole quantity at the PRE-TRADE
quote; the price shadow moved only after payment (`MarketService` flat `qty × unit` at every
judge/execute; `StandaloneEconomyPort` scales 1.0/1.0). Sell a large stack (paid full price,
then the price drops) → buy it back at the dropped price (then the price rises) → the round
trip ends with the same items plus minted money, repeatable forever. The audit's worked
example: ≈4,047 profit per 640-unit cycle at the reference seed (price 10, qty 100, e=0.5).

## The fix — settlement integrates the curve (§M23)

A trade of n units now settles for the integral of the item's own anchored curve over the
shadow travel the trade causes: ∫ anchorPrice × (anchorQty/q)^e dq from the current shadow
to the post-trade shadow. Each successive unit settles at the price the units before it
pushed the curve to; after the trade the shadow lands exactly where it always landed — the
curve, its anchors, its elasticity and the shadow's movement are UNCHANGED (no locked design
number was retuned; only settlement math changed). Buys and sells are symmetric. A buy that
drains the book prices its full quantity: the integral runs over the full traded quantity,
including the units below the book's display floor (for e<1 that integral is finite and
exact; the store's shadow still floors at 1.0 as before).

Seams:
- `logic/PriceMath.integratedTotal(anchorPrice, anchorQty, shadowFrom, shadowTo, elasticity)`
  — the pure integral (log form at e=1; flat at e=0 / degenerate anchors, mirroring
  `mimicPrice`; lower bound clamped to the shadow floor for e≥1).
- `store/SharedMarketStore.curve(key)` — the identical anchor selection `mimicPrice`
  evaluates (admin override → snapshot entry; reference basis at seed 100 / e=0.5 for modded
  keys) plus the current shadow. Null exactly when `mimicPrice` is null.
- `service/MarketService` helpers `curveTotal` / `buySettlementTotal` /
  `sellSettlementTotal` / `sellCurveRatio` — every settlement below runs through them, with
  the port's buy/sell scale applied to the integrated total exactly as it was applied to the
  flat unit before.

## Settlement paths covered (every one verified by grep + the suite)

| Path | Sites |
|---|---|
| Item buy | `judgeBuy`; `executeBuy` re-judges through it |
| Item sell (flat) | `judgeSell`; `executeSellMoney` → the priced core |
| Item sell (durability-valued) | `judgeSellPriced` + `executeSellPriced`: the caller's per-unit durability proportions are preserved — the total is scaled by (integrated average ÷ flat quote) at the judged/executed quantity. `executeSellPriced` is the ONE scaling point; flat sells settle through it too |
| XP desk | `judgeXpBuy`/`executeXpBuy` (re-judges), `judgeXpSell`, `executeXpSellMoney` |
| Enchant desk | `judgeEnchantBuy`/`executeEnchantBuy` (re-judges), `judgeEnchantSell`, `executeEnchantSellMoney` |
| All doors | text `/buy /sell /handbuy /handsell`, `/sellall`, `/esellall`, `/esell`, legacy `/backupmarket` + `/market`, and the GUI hub (single trades, sell-all, strip-all) — every door calls the service judges/executes above; no door computes money itself (grep-verified: the only flat `qty × unit` settlements in the codebase were the nine service sites, all rewired) |

Not settlement paths (read, confirmed, untouched): player-to-player `transfer` (moves a
declared amount), `MailService` escrow (the sender's own coin at declared amounts),
`settleSweep` (pays out already-earned outage ledger balances), `MarketRebuild` replay
(applies historical trades at their recorded totals), `DivinityBookExport` (a read-only
price feed for the NPCs pricing hook — it exports quotes, it does not settle),
`PromotedEconomy` (the Vault face: deposit/withdraw at caller-specified amounts; its
in-plugin caller is the service). The NPCs plugin's OWN backup market is a separate
codebase (its `PriceMath` port lives in that repo) and is NOT covered by this build.

## Conservation acceptance (MintFixConservationTest, both trees, standalone mode)

Declared tolerance: 1e-6 absolute on totals in the thousands — double rounding only.

- The audit's worked example is dead: sell 640 at the reference seed settles for
  **3,440.588** (the integral), the buyback costs exactly the same, net **0**.
- Sell→buy and buy→sell round trips net exactly 0 across snapshot items (two parameter
  sets), quantities 1–640; XP desk (incl. the 100-point seed drain: net ≤ 0); enchant desk.
- A full-drain buy→sell round trip LOSES the scarcity tail: net ≈ **−190.03** on the
  audit's book (the buy prices the curve below the display floor; the sale back starts
  from the floored shadow).
- Interleaved two-player, multi-desk closed sequence + a player-to-player transfer:
  total money and every item's shadow return to their starts — no faucet fired, none
  needed; at 1.0 scales there is no sink either. The round-trip "loss" versus the old
  pricing is the slippage the trader now eats on their own trade; the difference the old
  code minted is never created.
- Under a declared spread (sell scale 0.9, buy scale 1.0, PROMOTED on a fake port) the
  round-trip loss equals the spread on the sell leg to 1e-4 — the spread is the only sink.

## Deliberately NOT in this build

- Audit B2 (the /sellall aggregate daily-cap hole): untouched. Cap slicing mechanics in
  the judges are byte-identical (quantity still sliced against the flat marginal unit);
  the settled total of a sliced sale now lands UNDER the cap instead of exactly on it
  (the cap is a maximum; it still binds). The executes gained no new cap re-checks.
  (The XP desk's all-or-nothing cap refusal now compares the settled integrated credit
  instead of the flat credit — the cap binds what is actually paid; its refusal case in
  the suite still refuses.)
- Federation trend overlay (§M11): settlement integrates the LOCAL book curve; follow
  mode's bounded ±5% display adjustment on `bookQuote` is not integrated. Follow mode is
  inert in the shipped configuration (audit V6) — noted, not changed.
- Scales: standalone stays 1.0/1.0 by design — conservation now comes from the settlement
  math, not from a spread. No config values changed.

## Suite changes beyond the new tests

Nine pre-existing assertions encoded the OLD flat settlement on elastic books (e=0.5) and
were updated to the integrated values, each with a §M23 comment at the site; every updated
test keeps its original purpose (cap scope/slicing, gate behaviour, federation flows,
handback, modded mirroring trades):

- `EnchantMarketTest`: `outageBuyAndSellMoveMoneyBookAndLog` (its buy→sell ledger round
  trip now closes at exactly the starting 500 — a stronger assertion than the old one),
  `dailyCapSlicesEnchantSellsLikeItemSells`, `promotedDeskTradesRealMoney`.
- `DailySellCapScopeTest`: `realMoneyEnchantSellsAreNeverCappedAndNeverTouchTheCounter`,
  `backupXpSellsStillRefusePastTheCap`, `backupEnchantSellsStillSliceAtTheCap` (the
  sold-today counter now provably feeds the SETTLED credit).
- `FederationTest.xpTradesAndTransfersFlowThroughTheService` (the 100-point XP buy drains
  the seed stock: settles 10.0 integrated, not 5.0 flat).
- `MarketServiceTest.moddedItemsTradeInRealMoneyWhileMirroring`,
  `TradingGateTest.gateOnByDefaultKeepsPriorBehaviour` (same modded sale: 19.52 integrated,
  not 20.0 flat).

The integral itself is triple-checked: analytic form, a Simpson's-rule numeric integration
in a scratch probe (agreement to 1e-13), and the audit interval [100,740] reproducing
3,440.588204 exactly.

## Version

0.4.2 → 0.4.3 (pom + plugin.yml, both trees; hybrid carries its `-hybrid1` suffix).
SPEC §M23 added. Deploy only on Tyler's rollout word, under deploy law (fresh player
count in the same command chain as any restart).
