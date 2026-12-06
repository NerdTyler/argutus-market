# Argutus Market 0.1.1 — BUILD NOTES

Staged only. No push, no deploy, no live-server contact. One surgical
change over 0.1.0; everything else is byte-for-byte the verified
0.1.0 design (the two source trees still differ only in the
plugin.yml version line).

## The change: the master trading gate

**New config `market.trading-enabled`, default TRUE** — a fresh
install trades out of the box. The Argutus deployment sets it FALSE.

**Why it exists** (Gord's verification catch on 0.1.0): Tyler
approved deploying 0.1.0 in MIRROR MODE — mirroring + public price
feed live, trading off — because ArgutusNPCs' built-in backup
market still holds the live trading job until a separate
switchover. But 0.1.0 as built trades *modded items in real money*
while MIRRORING (SPEC §M4), and no config could stop it. Deployed
as-is, the mirror would have run a second modded market against a
separate book, next to the live one. The gate closes that gap.

**Where it binds** — the MarketService execution choke points, not
only the command layer. `MarketService.tradingRefusal()` is checked
FIRST in `judgeBuy`, `judgeSell`, `executeSellMoney`,
`executeXpSellMoney`, `judgeXpBuy`, `judgeXpSell`, and `transfer`;
`executeBuy` and `executeXpBuy` re-judge as their first act, so
they are hard-gated through the same check. That covers every trade
path: item buy/sell, sellall (its per-item core is
`executeSellMoney`), hand buy/sell, XP buy/sell, `/sendcash`, and
the `/backupmarket` + `/market` trade paths. Two command handlers
additionally early-refuse (`/sellall`, `/sendcash` in the parity
surface) so the player hears the mirror message on the first run
instead of a confirm prompt or a "nothing tradeable" line — the
service check underneath remains the binding one.

**The refusal** is one plain message at every door:
"Argutus Market is mirroring — trading still runs through the live
market for now." A refused trade mutates NOTHING — no balance,
ledger, book, trade-log, or event-log entry: a refusal is not an
economic act.

**Ungated in mirror mode, by design:** all read surfaces
(balance/value/information/search/baltop), `/market status`, admin
rebuild, mirroring sweeps (price snapshots + balance sweeps),
promotion evaluation — promotion still fires if Divinity dies, and
`/market status` then says so plainly with a "Promoted but gated"
line — federation join/trends/behavior, the public price feed, and
the receipts/event log.

## Tests

**94/94 green in BOTH trees** (vanilla Paper 26.3 under JDK 25,
hybrid 1.21.1 under JDK 21): the 89 of 0.1.0 unchanged, plus the
new `TradingGateTest` (5):

- gate OFF refuses every trade path (judge + execute, item + XP +
  transfer, mirroring real-money modded included) with the exact
  message, and balances/ledger/shadow/sold-today/trade-log/
  event-log are provably untouched;
- gate OFF refuses ledger trades in OUTAGE too, while the outage
  door itself still opens;
- gate OFF leaves reads, quotes, snapshot pass, and balance sweep
  working;
- gate OFF still promotes past the threshold and stays gated in
  PROMOTED (promoted-but-gated), the promoted book reading fine;
- gate ON (the default) keeps 0.1.0 behaviour — modded real-money
  sell, transfer, XP buy all execute — and toggling the same
  service off/on refuses/restores the same trade.

## Notes / awkward bits

- `executeBuy`/`executeXpBuy` carry no duplicate gate check of
  their own: their first statement re-judges, and the judge is
  gated, so no money can move — but a reader auditing only the
  execute methods should know the gate sits one call up.
- The gate is read once at enable (host wiring in
  `ArgutusMarket.onEnable`), like the rest of config; flipping it
  is a restart act, which suits a deployment-mode switch.
- `/market status` gained a permanent Trading line (enabled / OFF —
  mirror mode) plus the promoted-but-gated line when both apply.

## Staged artifacts

- `ArgutusMarket-0.1.1.jar` (vanilla, Paper 26.3)
- `ArgutusMarket-0.1.1-hybrid1.jar` (hybrid, Paper 1.21.1)
- `SHA256SUMS.txt`
