# Argutus Market — SPEC (§M)

Argutus Market 0.1.0 is the standalone home of the market layer that
previously lived inside ArgutusNPCs as SPEC §50 (price book), §51 (backup
market), and §51.7 (modded-item reference market). The pricing logic is a
faithful port — same numbers, same curves — with NPCs-internal services
replaced by seams:

| NPCs internal | Argutus Market seam |
|---|---|
| `MarketPriceHook` (reads DivinityEconomy files) | `economy/DivinityEconomyPort` behind `EconomyPort` |
| `VaultEconomyHook` balances | `EconomyPort` balance/deposit/withdraw |
| TownStore epoch day | host-supplied epoch day (config `day-zone`) |
| Hub GUI | gui/MarketHub (§M13) — since 0.2.0 |

## §M1 Purpose and provenance

The plugin began **based on DivinityEconomy** (0.1–0.2: money was
Divinity money, baseline pricing derived from Divinity). **0.3.0
decouples it (§M16)**: the default economy mode is *standalone* —
ArgutusMarket is its own economy, registers itself as the Vault
provider, prices from its own book, and syncs cross-server over
Nostr relays. DivinityEconomy survives in exactly two optional
roles: a **one-time import source** (`/market import divinity`)
and the **legacy-mirror source** for deployments that have not
migrated. It is not a runtime dependency; `plugin.yml` requires
only Vault. The `EconomyPort` seam (§M6) is how the modes are
implemented — `StandaloneEconomyPort` is the shipped default,
`DivinityEconomyPort` the legacy mirror. Locked numbers, inherited from
§50/§51/§51.7 and never retuned: shadow seed quantity **100**, elasticity
**0.5**, scrap reference default **1.0**, daily sell cap **400**, per-trade
max quantity **640**, snapshot retention **7 days**.

## §M2 Item identity

Items are registry keys only (`logic/ItemKeys`, ported from §51.7):
`namespace:path`, canonical lowercase, vanilla items keyed by their
`minecraft:` material name. There are no hardcoded item ids or namespaces
anywhere; a namespace that does not exist yet resolves and prices end to
end (proven by test). Modded = any key whose namespace is not `minecraft`.

## §M3 The price book (§50)

Quote order for any item: **live Divinity price → latest snapshot →
reference book → no quote**. The §50 shadow book is explicitly a *snapshot
cache of Divinity prices*: on cadence, live Divinity entries are recorded
as a dated snapshot (retention 7 days) and the shadow stock is reconciled
to the snapshot. Prices move on the mimic curve
(`logic/PriceMath`): `price × (anchorQty / currentQty) ^ elasticity`
evaluated on the shadow stock, which trades draw down (buys) and refill
(sells). Admin price overrides (`/setvalue`) anchor the curve instead of
the snapshot/reference basis until cleared.

## §M4 The backup market (§51)

Trades price off the book quote, scaled by the economy port's buy/sell
scales. Per-item-class access, exactly as §51.7: **vanilla items trade
only in outage/ledger mode; modded items trade at all times** (in real
Divinity money while Divinity lives). The outage ledger is per-player,
never negative, with the §51 daily sell cap (400, counted in money) and a
persisted trade log. When Divinity returns before promotion, each
player's positive ledger settles into Vault **exactly once** — the settle
flag lives in the player's shared shard (§M8), so settle-once is global,
and a failed deposit is retried, never double-paid.

## §M5 The reference book (§51.7)

Items Divinity never priced (modded items) price from the reference book:
a config-seeded table (`price-book.reference-prices`, with
`price-book.default-reference-price`, default 1.0 — the scrap value), a
seed shadow stock of 100, and elasticity 0.5. From there the same
shadow-learning curve applies: real trade volume moves the price.

## §M6 The EconomyPort seam

`EconomyPort` exposes: liveness, live price entries, buy/sell scales, and
balance/deposit/withdraw. `DivinityEconomyPort` is the legacy-mirror
implementation (liveness = the DivinityEconomy plugin present and
enabled; prices read from its `materials.yml`/`config.yml` with
mtime-based refresh; money via Vault's registered economy, re-resolved
per call). **`StandaloneEconomyPort` (0.3.0, §M16) is the default**:
its money legs are the market's own live book, its live tables are
empty by construction (the book is the only price source), and it
never touches Divinity. `NoOpEconomyPort` exists for tests and closed operation.

## §M7 Survival: MIRRORING → OUTAGE → (SETTLE | PROMOTION)

Two continuous shadow books: **prices** (§M3 snapshots) and **balances**
(every player's Divinity/Vault balance swept on a config interval,
default 5 minutes, plus a sweep on plugin disable).

- **MIRRORING** — Divinity live. Books mirror; modded items trade in real
  money (with the trading gate on — see below); vanilla items are
  Divinity's own market.
- **OUTAGE** — Divinity down. The §51 ledger market opens for vanilla
  items; modded trading continues in the ledger. Outage mode has **no
  expiry**.
- **SETTLE** — Divinity returns before promotion: settle-once (§M4),
  outage closes, books resume mirroring.
- **PROMOTION (forever mode)** — Divinity absent at startup *with money
  books present*, or absent continuously beyond the config threshold
  (default 24h): the shadow books promote to live. The plugin registers
  itself as the Vault economy provider, seeded per player as
  **last snapshot balance + ledger delta since the snapshot**. Prices
  serve from the book. Promotion is **STICKY** — never auto-handback; an
  admin runs `/market handback`, which diffs the promoted book against
  real Divinity balances and transfers the differences, aborting safely
  (restoring promoted state) if any leg fails.
- **CLOSED** — no books at all (fresh server, Divinity never present):
  the market cannot invent prices or balances and stays closed. A price
  book alone (e.g. a federated seed) is never a promotion basis — only
  money history is.

**Snapshot diagnostics (0.1.2).** The daily snapshot pass distinguishes
three conditions and logs each ONLY on entering it (and on recovery):
Divinity absent (unreachable — keep the previous snapshot); Divinity
present but its price table carrying no priced entries (a distinct,
honest line — Divinity-on-Mohist ships a materials.yml with
ALLOWED+QUANTITY and no PRICE fields, which is an empty table, not an
outage); and snapshots recording. The pass reads the SHARED book
first: when the sister instance already holds today's snapshot,
mirroring is satisfied silently and the state stays MIRRORING,
whatever this server's own Divinity carries. `/market status` and the
public feed likewise read the shared book (reloaded on change), never
a stale in-memory view.

**The master trading gate (0.1.1)** — config `market.trading-enabled`,
default **TRUE**: a fresh install trades out of the box. Set FALSE, the
market runs in **mirror mode**, the deployment shape for standing
alongside a live market that still holds the trading job (on Argutus:
ArgutusNPCs' built-in backup market, until the switchover): mirroring,
balance sweeps, price snapshots, the public price feed, federation, and
promotion evaluation all keep running — the mirror stays warm — but
every trade path (item buys/sells, sellall, hand trades, the XP market,
`/sendcash`, the `/backupmarket` + `/market` trade paths) refuses at the
MarketService execution choke points with one plain message and mutates
nothing: a refusal is not an economic act, so no balance, ledger, book,
or event-log entry moves. Promotion still fires under the gate if
Divinity dies; `/market status` then reports the state plainly as
promoted-but-gated. Without the gate, a mirroring instance would trade
modded items in real money next to the live market — two modded markets
running against separate books.

## §M8 Cross-server: one book, two doors

Everything economic lives in ONE shared store directory (config
`shared-store.path`, default `shared/` under the data folder): the book
file (`market-book.yml` — shadow, snapshots, overrides, outage and
promotion state) and per-player shards (`players/<uuid>.yml` — balance
book, ledger, sold-today, settle flags, promoted live balance). Instances
reload the book on mtime change and shards on read, so a trade, snapshot,
or delta on one instance is visible to the other on its next read.
Settle flags inside the player's shard make settle-once **global**.
**Promotion is global**: the flag lives in the shared book; whichever
instance crosses the threshold promotes the shared books and the other
serves identically. Handback is one global admin act. There is never a
split state.

## §M9 Receipts: the store decides, the events remember

Every committed economic act — trade buy/sell, balance snapshot sweep,
settle, promotion, handback, transfer, admin balance/value/stock acts,
federation join/revoke/behavior steps — emits ONE event carrying
everything needed to rebuild: actor/player id, item key, qty, price,
balance delta, resulting ledger-relevant state, timestamp, instance id.
Events are append-only and **hash-chained** (each names the previous
event's id). Numeric state rides in two delimited encodings (price
tables, balance tables) at full double precision, so a replay rebuilds
*exactly*.

Two implementations behind `EventLogPort`: a **file log** (default; one
JSONL file per instance in the shared events directory) and a **Nostr
log** (kind **30078**, NIP-78 application data; content = the event
payload as JSON; signed with the market identity, §M10).

**Threading (0.1.2).** Relay transports block (WebSocket round trips
with bounded timeouts), so no transport is ever touched from the
server thread. Receipt appends dispatch their resume + sign + publish
body onto a plugin-owned single-thread async executor (submission
order is chain order; the chain is assigned inside the task); the
price feed (§M10) dispatches its sign + publish the same way; and the
federation pass (§M11) — DM fetch/send and upstream book fetches —
runs on the async scheduler. The sync minute tick keeps only
in-memory and local-file work (lifecycle, settlement, snapshots,
balance sweeps). The wiring is pinned by tests: with a capturing
executor, no transport call happens until the queue drains. The log
**authorizes nothing**: spend/quote paths never read it. Its only reader
is `/market rebuild` (admin, two-step): replay into a FRESH candidate
store, diff against live, report. Promoting the candidate is a separate
explicit admin act (`/market rebuild promote`, two-step) that refuses
while the diff is non-empty and is itself logged. The rebuild drill —
script a history, burn the store, rebuild from the stream (file log, and
Nostr log against an in-test fake relay), diff must be empty — is a test
in the suite, not a promise.

## §M10 Identity and the public feed

The market has ONE Nostr identity, used for the kind-0 profile, the
public price feed, and the receipt log (one key does every job). Three
modes, config-selected:

- **AUTO** (default): the plugin generates its own keypair on first run
  (stored in the host data folder, 0600 — never in the repo).
- **OWN KEY**: the operator supplies a dedicated keypair's `nsec` in host
  config/env. It is read once into the signer and never written anywhere
  else — not into events, not into logs (a test runs every output path
  with a known key and asserts the secret appears in none, in hex or
  bech32 form).
- **BUNKER**: a NIP-46 remote-signer connection string; the key never
  touches the server. The signer verifies every event the bunker returns
  before publishing it.

**Use a DEDICATED key for the market — never a personal nsec.** The
bunker mode exists for operators who want the key off the box entirely.
The plugin never asks for, logs, or transmits a personal identity key.

**The public price feed is on by default**: the book's current quotes as
signed kind-30078 events (`d=price-book`) from the market identity to a
short built-in list of well-known public relays (config-overridable, one
switch turns the feed off; republishes when a quote moves beyond the
config threshold or on the config interval). Two streams, two content
rules, stated plainly: **the feed carries prices and book state only —
never balances, never per-player trades, never ledger data. Receipts go
only to owner-configured relays (or the file log). Economic data never
goes to public relays.** `/market status` shows the active npub and
which mode set it.

## §M11 Federation: one market, by choice

Book source, config `market.book-source`:

- **seed** — at first run, import the upstream market's signed public
  book once (signature verified against `market.upstream-npub`;
  unsigned or wrongly-signed books are rejected). From then on the book
  is the operator's own and diverges freely. No trends are ever sent or
  counted in seed mode.
- **own** — no upstream; the book is built locally. The market may still
  *be* a hub: markets that join it steer its prices as below.
- **follow** — one shared demand pool with the federation.

The default for a fresh install is `seed` from the default upstream, so
a new market is ready out of the box. **The notice is a requirement, not
decoration**: the shipped config carries it as its header comment, the
console logs it on first run, and `/market status` permanently shows the
book source. Consuming the feed **sends nothing** from the adopter's
server — no balances, no trades, no telemetry; it is a subscription to
public signed events, full stop.

**Follow mode — one demand pool.** Each participating market computes an
item's price from the *combined* trade volume of the whole federation:
the mimic curve evaluated on (local volume + all accepted remote volume)
for the window. Influence flows both ways — the hub's prices move from
its followers' trends too. Local money never moves between servers; only
demand signals do. **Trend reports travel as NIP-17 gift-wrapped DMs**
between market identities (per item: buy volume, sell volume, window
bounds) — volumes are not public data; the public feed stays
prices-only. A market may report to multiple upstreams; an upstream
aggregates and sends its aggregate back downstream.

**Joining is approved by the act itself.** On first run with federation
active, the install mints its identity and sends a signed join DM
(npub, display name, relay endpoints) to its upstream. A well-formed,
validly-signed join *registers* the sender in the hub's federation
registry (npub, name, first seen, last report) — no whitelist, no
approval step, no auto-accept switch. Malformed or unsigned joins
register nothing (an unsigned DM cannot even be unwrapped and read).
The operator's control is the **denylist** (config +
`/market federation revoke <npub>`): a revoked member's reports are
ignored and its joins refused until the operator un-revokes it
(`/market federation unrevoke`). The registry, denylist, and trust
scores persist across restarts (behavior counters are working state and
restart fresh).

**Bounded influence is what makes open joining safe.** Remote trends
can move a price at most a config % per sync window (default **5%**),
regardless of reported volume; each reporter's per-item counted volume
is capped (default 1000). A lying reporter can nudge, never swing.

**The behavior check.** The hub scores every reporting member every
sync window (deterministic, statistical — it scores consistency, it
does not claim to prove intent):

1. *Self-consistency* — reported volumes vs the member's own published
   book: volume that large should have moved its prices along the
   curve; persistent mismatch flags.
2. *Curve consistency* — the member's published prices vs what the
   combined-volume curve predicts from its reports; sustained
   divergence flags.
3. *Volume plausibility* — reported volume vs the federation's
   per-item norms; sustained outliers and repeated cap-hitting
   (probing the cap window after window) flag.
4. *Manipulation patterns* — offsetting buy/sell volume on the same
   item in one window (wash), alternating-sign nets window after
   window (pump shaping).
5. *Protocol hygiene* — malformed reports, replayed windows (rejected
   + flagged), clock-skew abuse.

**The ladder** (thresholds config-tunable; every step written to the
event log and surfaced to the operator): each member carries a trust
score (start 100; a flag costs 15 by default; a clean window restores
2). Below the de-weight threshold (70) the member's influence scales
down proportionally. Below the quarantine threshold (40) its reports
are ignored entirely and the operator is alerted. Sustained quarantine
across a config number of consecutive windows (default 3) auto-revokes
it into the denylist, operator alerted; **reinstatement is the
operator's act**. `/market status` shows per-member score, weight, and
active flags; the operator can override any step by command
(`/market federation weight|lift|reinstate|revoke`).

Tyler's market is the shipped default hub (its npub is the default
`market.upstream-npub`, filled in at publish time) — but the protocol
is symmetric: any market can be an upstream. "Main" is a default, not
a privilege baked into code. Tyler's own servers run `own` — they ARE
the main market.

`/market status` in follow mode shows: upstream npub, federation size,
last trend sync time, and current remote-influence share. The first-run
notice in follow mode adds: your market's trade trends are shared
privately with your upstream and its prices partly shape yours — one
market, by choice.

## §M12 The XP market

Experience points are a priced commodity in the shared book under the
reserved synthetic key **`argutusmarket:xp`** — internal, documented;
not an item, and it never appears in item surfaces (`/search`, tab
completion). Price basis: the config reference seed
(`xp-market.seed-price`, default 0.05), then the same shadow-learning
curve as items from real trade volume — so the XP price is shared
across both servers like every price. `/xpbuy <amount>` /
`/xpsell <amount>` (amounts in experience points, two-step confirm)
flow through the same service, event log, and trading gate as item
trades. Sell deducts XP points from the player's total experience and
credits money at the book price; buy debits money and adds XP points.
**Refusals are clean and total** — insufficient XP, insufficient
funds, or no book price: no partial fills, both balances untouched.
Config-gated as `xp-market.enabled`, **default TRUE**.

## §M13 Command parity

Parity is deliberate: the switchover from NPCs' built-in market and
from Divinity changes nothing a player types. One implementation backs
every surface.

NPCs backup market (primary legacy surface):

| Command | Shape |
|---|---|
| `/backupmarket` | `[balance\|info\|buy\|sell]`, two-step confirm on trades |
| `/market` | alias surface on the same handlers (`price` ≈ `info`), plus `status`, `handback`, `rebuild`, `federation` |

DivinityEconomy 4.0.0 set (the primary parity target; verified against
the shipped jar's plugin.yml):

| Command | Shape |
|---|---|
| `/buy` `/sell` | `<material> <amount>`, two-step confirm |
| `/sellall` | `[items...]` with `!<exclusions>`, two-step confirm |
| `/handbuy` `/handsell` | `<amount>` (main-hand item) |
| `/value` | `<material> <amount>` |
| `/information` `/handinformation` | book quote |
| `/handvalue` | `<amount>` |
| `/balance` | `[player]`, aliases `bal`, `cash`, `money` |
| `/baltop` | command `listbalances`, `[page]` |
| `/search` | command `listitems`, `<item> <order type> [page]` |
| `/sendcash` | `<player> <amount>` — a Vault transfer in every mode; in promoted mode it draws on the promoted book |
| `/xpbuy` `/xpsell` | §M12 |
| `/ebuy` `/esell` | `<enchant> <levels>` on the held item, two-step confirm (§M15) |
| `/esellall` | strip every enchant in the WHOLE inventory, two-step confirm (§M15; scope corrected in §M20 — Divinity's scope, not held-item) |
| `/evalue` | `<enchant> <levels>` |
| `/einfo` | per-level book quote |
| `/ehandvalue` | the held item's enchants, valued |
| admin `/editbal` `/setbal` `/clearbal` | balance admin (ledger/promoted modes), two-step confirm |
| admin `/setvalue` (alias `setprice`), `/setstock` | against the price book |

Item arguments accept Divinity-style material names for vanilla AND
full registry keys for modded — a superset of Divinity's grammar.
(Corrected in §M20: through 0.3.2 that superset claim was only
half true — Divinity's shorthand alias tables, its quantity-less
forms, its comma sellall grammar, and several argument shapes had
no Argutus reading, so a Divinity-shaped command line did NOT
always parse identically. 0.4.0 closes the grammar in full; see
§M20.)

**Collision rule**: while DivinityEconomy is installed, its
registrations answer the bare names — it is the live economy.
Argutus' identical commands are understudies (namespaced fallback) and
take over the bare names the moment Divinity is absent. Never fight
Divinity for a live command.

**The GUI hub (0.2.0)** — the last surface the NPCs built-in had and
the standalone lacked; parity with the NPCs hub is now complete.
`/backupmarket` with no args and `/market gui` open a chest hub in
the board language players already know: a paged item grid priced
from the shared book under a balance header, a quantity view with
buy/sell ladders, sell-hand and sell-all tiles on the board face,
and tiles into the XP view (§M12) and the enchant view (§M15). One
deliberate divergence: where the NPCs hub traded on the quantity
click, the hub judges and ARMS on the quantity click and executes
on a confirm tile — the house two-step law binds the GUI exactly
as it binds text. All trades flow through MarketService's
judge/execute paths (same caps, same event log), and the
`market.trading-enabled` gate binds the GUI exactly as commands:
gate off, the hub opens browse-only — quotes visible, no confirm
tile renders, and every trade click answers with the mirror-mode
refusal. Rendering discipline: an entry the platform cannot
materialize as an item stack shows as a named placeholder tile
(paper) with its key and quotes and stays tradeable by click where
the underlying item can exist; an unrenderable key never crashes
the hub. Grid, pagination, quote formatting, and click→action
mapping live in the Bukkit-free logic/HubGrid; the inventory
listener only translates clicks.

**Divinity-only surfaces with no Argutus equivalent**: as of
0.3.0, **none among economy surfaces**. Economy mail — the last
named gap — is an Argutus feature now (§M17: `/mail`,
`/market mail`, `/market linknpub`), superseding the earlier
ruling that left it Divinity-only. (Corrected in §M20: the
0.3.x claim that `ehelp` was "the only unported surface" was
wrong — the 0.3.2 parity audit found 23 gaps behind it,
including the whole PlaceholderAPI expansion, the alias
tables, and the variant price books. 0.4.0 ports `ehelp` too
and closes the audit; the one deliberate exception is
Divinity's money-notification inbox, which Tyler ruled out —
Argutus mail (§M17) is its own design, not a parity target.)

## §M14 Config reference (abridged)

`market.book-source` (seed|follow|own), `market.upstream-npub`,
`market.upstream-relays`, `market.trading-enabled` (the §M7 master
gate; FALSE = mirror mode); `federation.trend-window-minutes`,
`federation.max-influence-percent`, `federation.per-reporter-volume-cap`,
`federation.denylist`, `federation.behavior.*` (the §M11 ladder);
`shared-store.path`; `price-book.snapshot-retention-days`,
`price-book.reference-prices`, `price-book.default-reference-price`;
`backup-market.daily-sell-cap`, `backup-market.max-qty`;
`survival.promotion-threshold-hours`,
`survival.balance-snapshot-interval-minutes`; `nostr.identity.private-key`,
`nostr.identity.bunker`, `nostr.relays`, `nostr.trusted-pubkeys`;
`price-feed.enabled`, `price-feed.relays`, `price-feed.move-threshold-percent`,
`price-feed.interval-minutes`; `xp-market.enabled`, `xp-market.seed-price`;
`day-zone`. Every server-specific value is config; defaults are neutral.

**0.3.0 additions (§M16/§M17)**: `market.economy-mode`
(standalone|legacy-mirror; default standalone),
`market.take-over-economy` (default false — a foreign Vault
provider is never hijacked silently), `market.sync-transport`
(nostr|shared-store; default nostr), `sync.interval-seconds`
(default 45), `export.divinity-path` (the NPCs continuity
export, standalone only), `mail.enabled`, `mail.expiry-days`
(default 30), `mail.notify-linked` (default true),
`mail.max-attachments`, `mail.max-body-chars`.

## §M15 The enchant market (0.2.0)

Divinity's enchant desk, ported on the same disciplines as the item
market. Tyler's order (2026-12-06): the enchant market joins.
(Economy mail, Divinity-only when this section was written, became
an Argutus feature in 0.3.0 — §M17.)

**Commodity class.** Enchants are a distinct class in the same book
under their own key space, `enchant:<path>` (a namespace-carrying
path keeps its namespace: `enchant:somemod:rage`). The keys never
collide with item keys or the XP key, and item surfaces (search,
sellall, tab completion, the hub board) exclude them — the enchant
desk is their only surface. Being colon keys, the store prices them
from the REFERENCE book (§M5) exactly like modded items: shadow
seeded at the reference seed quantity, the same mimic curve learning
from real trade volume.

**Basis.** The port reads Divinity's `enchants.yml` beside
`materials.yml`, the same file-basis pattern (§M6): same tolerant
parse (PRICE / QUANTITY / ELASTICITY / ALLOWED, case-insensitive,
optional wrapping section), names bridged by lower-casing
(SHARPNESS → `enchant:sharpness`). The host's basis refresh folds
the live table into the reference basis — Divinity's price wins for
every enchant it prices; the config reference table or the scrap
default covers enchants Divinity never priced; the last-good table
is kept across an outage, so the basis does not fall to scrap the
moment Divinity goes dark. The up-but-priceless condition (a table
carrying ALLOWED+QUANTITY and no PRICE — the hybrid server's
Divinity files) parses to no basis from Divinity, exactly as
materials; the sister instance's priced snapshot covers the shared
book meanwhile. Divinity's own alias table is not read: a name that
lower-cases onto no registry enchant never resolves at the trade
layer.

**Access class.** Enchants are Divinity-priced commodities, so they
take the vanilla items' rule: while Divinity lives, its own enchant
desk answers (this surface is the understudy, per the §M13
collision rule) and `enchantGateError` refuses here; the desk trades
in OUTAGE (ledger money) and PROMOTED (real money). The master
trading gate binds it like every trade surface.

**Held-item model.** Buying applies enchant levels to the held
item; selling strips them; `/ehandvalue` values the held item's
enchants. The service layer is Bukkit-free and judges on
(current level, max level) integers; the callers (text doors, the
hub's enchant view) read/apply/strip the item and restore on
refusal, in the items order (strip first, money second, restore on
a failed payment). Enchanted books carry theirs as stored enchants.

**Refusals are total** for the classes where a partial trade would
lie: insufficient funds, the enchant not on the item (or fewer
levels than asked), levels that would pass the item's max level,
and a book stock shortfall. The daily sell cap slices, exactly as
item sells slice; per-trade levels are bounded by
`backup-market.max-qty`, as items are.

**Surface.** `/ebuy <enchant> <levels>`, `/esell <enchant>
<levels>`, `/esellall`, `/evalue <enchant> <levels>`, `/einfo
<enchant>`, `/ehandvalue` (§M13 table), two-step confirm
throughout; and the hub's enchant view: held-item summary, a paged
enchant list with per-level quotes, the levels ladder with the
same confirm tile, and a strip-all tile mirroring `/esellall`'s
two-click arm. Every enchant trade lands in the trade log and the
event log as a TRADE_BUY / TRADE_SELL act under its enchant key,
and the book — enchant prices included — is shared cross-server
(§M8) and broadcast on the price feed (§M10).

## §M16 Decoupling: standalone economy + relay sync (0.3.0)

Tyler's order (2026-12-06): "Decouple the plugin from divinity
servers and use the nostr relays." Three moves, one release.

**Economy modes.** `market.economy-mode: standalone` (default
for fresh installs) vs `legacy-mirror` (the exact 0.2.0
behaviour, kept working). In standalone mode the plugin does
NOT read Divinity materials/enchants/userdata on any tick,
does NOT sweep balances from Divinity, and does NOT wait for
a 24h absence or promotion: the service state pins to
PROMOTED at boot and the plugin registers itself as the Vault
Economy provider (Vault remains the money interface for other
plugins). Known balances (the import's, or the mirroring era's
books) become live accounts at boot (`STANDALONE_START`).
Prices come from the Argutus book — seeded by the import or
by config/scrap/reference — and balances are Argutus-owned
from boot/import onward.

**Provider conflict.** If another Vault economy provider is
already registered in standalone mode, the market never
silently hijacks it. A pure decision (`ProviderDecision`):
no foreign provider (or our own) → REGISTER (priority High);
foreign provider + `market.take-over-economy: true` →
TAKEOVER (priority Highest, loudly logged — the deliberate
migration posture); foreign provider without take-over →
BLOCKED: no registration, the market opens read-only, and
every money act refuses with a message naming the conflict
and the remedy. The decision is computed before startup; a
blocked market still serves prices and mail reading.

**The one-time import.** `/market import divinity [force]`
(admin, two-step confirm) is the ONLY Divinity read left in
standalone mode — a deliberate act, never a tick. It reads
Divinity's data folder once through the `DivinityDataSource`
seam (tables via the port's tolerant parses; userdata
balances when they are YAML with a balance-shaped field —
any other storage shape reports "not readable" instead of
guessing) and seeds: materials → a price snapshot for today
(**import fidelity: at seed, the book quote EQUALS Divinity's
table quote** — proven by test), enchants → the persisted
imported basis, balances → the balance book to the cent, and
in standalone also live accounts at once. It refuses to re-run
over a book that already holds player money unless forced.
The import is event-logged (`DIVINITY_IMPORT` with its full
payload) so the rebuild tool replays it exactly. The old
Divinity port's periodic snapshot/sweep paths are gated to
legacy-mirror (snapshotPass is MIRRORING-only by construction).

**Relay sync.** The §M9 receipt stream IS the sync payload —
no parallel stack. Instances sharing the market identity
publish their hash-chained events (kind 30078) to the
operator's configured sync relays (`nostr.relays`) and apply
each other's: price-book snapshots/deltas, balance snapshots,
promotion/handback, mail claim state, and the identity
directory (§M17) all ride it; federation trend reports already
travel as NIP-17 DMs (§M11) and are unchanged. Market state
announcements (`sync-state-<instance>`) let peers see each
other's state/book day. Consumers verify, for every event:
the Schnorr signature, the hash-chain id (`idValid()`), and
that the author is trusted (own identity ∪ federation members
in good standing ∪ `nostr.trusted-pubkeys`) — anything else is
rejected. Application is idempotent by event id (a durable
cursor: applied-id set + published watermark + last-applied
timestamp); on reconnect the engine backfills since the
cursor and replays apply nothing twice. **Privacy fence:**
balances and ledger data travel ONLY on the operator's
private sync relays — the public price feed (§M10) carries
prices and book state only, never balances, never trades,
never player UUIDs (a test asserts all three). The local
on-disk store remains a cache/fallback: a relay outage queues
sync in the local log/outbox and never blocks trading or the
server thread (all transport I/O runs on the async sync tick —
the 0.1.2 law). `market.sync-transport: shared-store` keeps
the 0.2.0 shared-directory transport working.

**NPCs continuity export.** ArgutusNPCs' MarketPriceHook
reads DivinityEconomy's data FILES read-only. In standalone
mode the market maintains a **Divinity-format export** of its
book (materials.yml + enchants.yml, Divinity's own field
shape: ALLOWED/QUANTITY/PRICE/ELASTICITY) at
`export.divinity-path`, refreshed on the snapshot cadence and
rewritten only when the book moved — so file-reading
consumers keep pricing from Argutus data after Divinity is
removed, with no NPCs change. Modded item keys are not
exported (Divinity's format is a vanilla-material table);
enchant keys export by upper-cased path. Unlike hybrid's
priceless Divinity file, the export carries a real PRICE for
every entry — Argutus has prices for everything in its book —
so the export actually FIXES that basis. In legacy-mirror no
export is written: Divinity owns its files there.

**Zero-effect migration, by construction.** The live swap is
built so players and NPCs see no change: the import seeds
quotes equal to Divinity's last quotes (fidelity test),
balances to the cent, the export keeps the NPCs hook pricing
from Argutus data, and Vault consumers keep the same
interface with Argutus as provider. The per-server checklist
Gord executes inside one empty-gated restart is in
BUILD-NOTES (staged-market-0.3.0).

## §M17 Cross-server mail (0.3.0)

Tyler's orders (2026-12-06): mail is an Argutus feature —
addressable by username AND npub, items allowed, with
try-and-warn cross-version delivery and sender-funded
compensation for what cannot cross.

**Mailboxes and commands.** A mailbox per player (Minecraft
UUID), deliverable in game on ANY connected market instance.
`/mail inbox|read|claim|send`, `/market mail …` as an alias
over the same handlers. Composing follows the house two-step
discipline: `/mail send <player|npub> [message]` drafts,
`/mail attach money <amount>` stages money, `/mail attach
hand` escrows the held stack OUT of the inventory into the
draft (cancel/quit hands it back), `/mail attach fund
[amount]` stages the compensation fund, and `/mail confirm`
is the act that debits and sends.

**Transport.** The §M16 sync layer. A mail payload is NIP-17
gift-wrapped TO THE MARKET IDENTITY ITSELF (the fleet shares
one identity, so every instance can unwrap it and nobody else
can read it) and published to the operator's private sync
relays — content is never plaintext on any relay, public or
private (a test asserts the body never appears in published
JSON). A local outbox retries unacknowledged pieces on the
courier tick. Receipt events carry METADATA only
(`MAIL_SENT` / `MAIL_CLAIM` / `MAIL_DELIVERED` /
`MAIL_EXPIRED` / `MAIL_FUND_RETURN`): ids, parties, amounts —
never bodies, never item payloads. Claims are idempotent by
the piece's own flags + the hash-chained log: money pays
exactly once, each item delivers exactly once (in exactly one
form), a claim event that syncs in only ever MARKS — the
paying happened on the instance that took the claim — and a
claim that outruns its wrap is remembered as a pending claim
and applied at filing time. Unclaimed mail expires (config
`mail.expiry-days`, default 30): money refunds to the sender,
items return as a return mail, the unspent fund goes home —
each exactly once, fenced by the expiry-processed set.

**Identity directory.** UUID ↔ current Minecraft username ↔
optional linked npub, stored with the mail desk and synced as
`DIRECTORY_UPDATE` events like other market state (latest
stamp wins). Addressing accepts a username or a linked npub;
both resolve to the UUID mailbox. Linking:
`/market linknpub <npub>` mints a one-time code (10 minutes);
the player proves control by sending that code in a NIP-17 DM
FROM that npub to the market npub — sender and signature are
verified by the unwrap itself; wrong sender, wrong code, and
expired challenges never match. **The plugin never asks for,
accepts, or transmits an nsec anywhere.** `/market unlinknpub`
removes the link. A linked npub enables optional NIP-17
arrival notifications (config `mail.notify-linked`, default
ON): the notification says mail arrived — never the body.
Unlinked players lose nothing in game.

**Items — the try-and-warn rule** (Tyler's ruling,
2026-12-06, replacing escrow-only). Every attachment is
captured BOTH ways at send time: the **exact form** (the
serialized stack + the platform tag that wrote it; plain items
— key + count — ARE their exact form) and the **portable
form** (registry key, count, enchantments as (enchant key,
level), display name/lore as plain text, damage as a fraction
of max durability, an unbreakable flag, and any other
components mappable generically by key). On the claiming
platform the plan is one of three, and the UI states it:
- **EXACT** — the original delivers here (platform tag match,
  or a plain item whose key exists).
- **COPY** — the base key exists here but the original cannot
  be read: a crossed copy is rebuilt from the portable form.
  The claim UI offers the CHOICE — take the crossed copy now,
  or keep the exact original for its origin server. Claiming
  either form spends the item's claim exactly once; the other
  form is burned. At copy claim the player gets the crossing
  report: what carried and what did not, BY NAME — never a
  silent loss.
- **HELD** — the base key does not exist here at all: no copy
  is offered, nothing is substituted; the mail shows the item
  held in escrow with a warning naming the item and where it
  can be claimed exactly.
At SEND time, attaching a component-bearing item prints the
best-effort warning: cross-version delivery will be attempted
and any losses reported to the recipient at claim.

**Compensation — sender-funded crossing insurance**
(Tyler's ruling, 2026-12-06). A recipient may accept money in
exchange for what could not cross — paid from a fund the
SENDER attaches, never minted by the system. Valuation is
from the market's own books (pure, unit-tested): a lost
enchantment is worth its enchant-book quote × levels; a lost
item (base key missing) its item-book quote × count; an item
or enchant with no book price values at its reference/scrap
basis. An unmappable component has no book existence — it is
named, and worth 0. At send, the estimated total loss (the
item plus every enchant on it, per attachment) is computed
and shown with the attached coverage; `/mail attach fund`
with no amount defaults to the full estimate; any amount ≥ 0
is allowed; the fund escrows from the sender's balance at
confirm exactly like a money attachment. At claim, per item,
the recipient chooses: (a) the crossed copy as-is — original
spent; (b) the crossed copy PLUS money for each missing part
at book value, paid from the fund — a part is compensable
only up to what the fund still holds, and the claim screen
shows covered vs uncovered parts honestly before the choice;
or (c) decline settlement — the exact original stays in
escrow, the fund untouched for that item. For a base-missing
item: (a) the item's full book value from the fund (item
spent) or (b) keep escrow. Taking money for any part settles
the WHOLE item — no later exact claim — and the claim screen
says so before the two-step confirm. The fund is shared
across a mail's items (first settled, first covered); partial
claims leave the remainder attached to the remaining items;
the unspent remainder returns to the sender when the mail is
fully claimed (with the completing act) or expires — every
movement through the event log under the mail's claim
identity, exactly-once and replay-safe like the rest of mail.

## §M18 Early Vault registration (0.3.1)

The bug (live, 2026-12-06): with DivinityEconomy removed,
ArgutusCompanies and ArgutusFactions disabled themselves at
enable on both servers — "Vault economy provider not found —
cannot run money systems. Disabling." In 0.3.0 the market
registered its Vault economy during onEnable, and dependents
enabling in the same window checked the ServicesManager
before that registration landed; with Divinity gone there
was no earlier provider to mask the race. The fix is in the
market, in two parts:

**Load order.** plugin.yml declares
`loadbefore: [ArgutusCompanies, ArgutusFactions]`, so this
plugin loads (and enables) ahead of the two dependents
whose enable-time check hard-fails without a provider.

**Registration at load.** In standalone mode the provider
decision (§M16: REGISTER / TAKEOVER at Highest only with
`market.take-over-economy: true` / BLOCKED) is made during
**onLoad**, and a REGISTER or TAKEOVER outcome registers the
Vault economy in the same breath — before any plugin's
onEnable runs. The store and the Vault face (PromotedEconomy,
backed by a StandaloneEconomyPort over that store) are
constructed in onLoad: data-folder reads are legal there,
and the face delegates to the loaded store and nothing else,
so a call arriving between load and enable is served from
the book — fail-safe, never an NPE from a half-built plugin.
onEnable detects the landed registration through the
EarlyRegistration bookkeeping (the pure record of the
load-time decision) and does NOT register again: the
startup promotion hook stands down with a log line, and
`/market status` states that the provider registered during
onLoad. A handback unregisters and frees the bookkeeping,
so a later promotion may register again. In legacy-mirror
mode onLoad registers NOTHING — Divinity remains the
provider, the decision is NOT_APPLICABLE, and onEnable
behaves exactly as in 0.3.0.

Honest seam: the load-time decision sees the providers
registered by other plugins' onLoad (in the house fleet,
only this market registers then). A foreign economy that
registers later, at enable, at a higher service priority
can still displace this one — the same exposure 0.3.0 had;
the BLOCKED posture governs what is visible at load.

## §M19 Sell-amount keywords (0.3.2)

The gap (live, 2026-12-06): a player ran
`/sell COBBLESTONE max` and was refused — "Amount must be
a positive number." DivinityEconomy accepted `max` as a
sell amount, meaning everything the seller holds; the §M5
parity port parsed amounts as bare integers only and never
implemented the words. (Correction, §M20: Divinity's sell
bytecode checks the `max` word ONLY — `all` was never a
Divinity word. Argutus accepts `all` alongside `max` as a
deliberate superset and keeps it.)

**The rule.** On the SELL side only, the amount argument
of the parity doors accepts `max` or `all` (any case),
resolved at judge time against what the seller actually
holds, through the one shared pure parser
(`logic/AmountWords`):

- `/sell <item> max|all` — the total held of that material
  (the same inventory count the sell judge already takes).
- `/handsell max|all` — the total held of the hand
  material.
- `/esell <enchant> max|all` — the levels of that enchant
  the held item carries (the enchant desk's amount is a
  count against a held quantity, so the word applies the
  same way).
- `/xpsell max|all` — the player's total XP points (the
  same total the XP judge already reads).

A keyword against an empty hand resolves to 0 and meets
the doors' existing qty <= 0 refusal — never a sale of
nothing. Numbers pass through untouched (the judges keep
their own clamps and refusals), and garbage is still
invalid. The two-step confirm is unchanged and keys on
the JUDGED quantity, as always; the confirm echo repeats
the typed word, so re-running a keyword command after the
held count changed re-judges against the new count and
re-arms rather than confirming a stale quantity.

**The buy side is deliberately untouched** (in 0.3.2).
`/buy`, `/handbuy`, `/ebuy`, and `/xpbuy` stay numeric-only:
what "buy max" would mean — capped by balance, by book stock,
or by both — is the owner's ruling to make, not this
port's. A buy command given `max` keeps today's
not-a-positive-number refusal. (Superseded in §M20: Tyler
ruled for Divinity's behaviour — 0.4.0 gives the item/XP buy
doors `max` with Divinity's free-space / max-tradable
semantics; `/ebuy` stays numeric, as Divinity's enchant buy
has no max form in the jar's grammar either.)

Honest seam (closed in §M20): the market's own legacy door,
`/backupmarket sell <item> <qty>`, parsed a bare quantity
and refused the words the same way in 0.3.2. 0.4.0 routes
its amounts through the same AmountWords parser — the
legacy door speaks the same amount language as every other
door now.

## §M20 The full Divinity parity closure (0.4.0)

Tyler's order (2026-12-07): close EVERY gap in the 0.3.2
parity audit (PARITY-AUDIT-0.3.2.md — 23 gaps, 7 cosmetics,
against the DivinityEconomy 4.0.0 jar's bytecode and the live
data folder); where a gap was design-flavoured, ADOPT
DIVINITY'S BEHAVIOUR as the default. One exception, Tyler's
ruling minutes later ("except mail, keep our mail"): audit
gaps 14 and 15 — Divinity's money-notification inbox
(`/readmail`, `/clearmail`, `/economynotifications`) — are
deliberately NOT closed. Argutus mail (§M17) is its own
design, not a parity target; no inbox was built and the mail
surface is untouched by this section.

**Amount grammar (gaps 1, 2, 3, 5, 23).** Every trade door
now reads Divinity's full amount grammar. Quantity-less forms
default to 1: `/buy`, `/sell`, `/handbuy`, `/handsell`,
`/xpbuy`, `/xpsell`, `/esell`. Buy-side `max`: `/buy <item>
max` fills the player's free inventory space for that item
(Divinity's getAvailableSpace, still bounded by balance,
stock, and the judge); `/handbuy max` the same for the hand
item; `/xpbuy max` buys the max tradable XP under the judge
and caps. `/handvalue` bare or with `max`/`all` values the
whole held stack. `/esell` with no amount sells 1 level;
`/esell max` (single-arg) sells ALL enchants on the held
item; `/esell <enchant> max` keeps its per-enchant meaning.
`/backupmarket buy|sell` route amounts through the shared
AmountWords parser with the held/free-space counts — the
legacy door speaks the same language (closing §M19's honest
seam).

**Enchant scope (gap 6).** `/esellall` strips the WHOLE
inventory, Divinity's scope (PlayerManager inventory-wide) —
the §M13/§M15-era text describing held-item scope as the
design is corrected above; held-item strip-all survives as
`/esell max` and the hub's Strip-all tile.

**Sellall grammar (gap 7 — the correctness-critical one).**
`/sellall` accepts Divinity's comma form: ONE argument may
carry a comma-separated list, and a leading `!` excludes the
WHOLE list (`/sellall !dirt,stone` excludes dirt AND stone).
The space form keeps working; the forms mix. The pure parser
is `logic/SellAllList`; its tests replay the 0.3.2 incident
shape and prove the protected items survive.

**Search order (gap 8).** `/search` (listitems) speaks
Divinity's order vocabulary — ALPHABETICAL/ALPHA/A, PRICE/P/
VALUE/V, STOCK/S/AMOUNT — with `+`/`-` direction prefixes
(bare-word defaults: name ascending, price and stock
descending; Argutus's `name` word stays as a superset). An
unknown order is an error message, never a silent fallback
(`logic/SearchOrder`).

**Names (gaps 9, 21).** Every alias in Divinity's plugin.yml
is registered to the same handlers: pay, transfer (sendcash)
· hb, hs · val · materialinfo/minfo/iteminfo · handinfo ·
hv · es, eb, ev, ei, ehv · xps, expsell, leveldown · xpb,
expbuy, levelup · bt, listbal · itemlist/itemslist/items/
find · adjustbal, setcash/setbalance, clearcash · de
(ehelp) · setquantity (setstock). Item arguments resolve
through Divinity's shorthand alias tables (~26k material,
~11k potion, 78 enchant entries from its live
materialAliases.yml / potionAliases.yml /
enchantAliases.yml) in EVERY item-argument position.
Resolution order is law: canonical key first, alias table
second — an alias never shadows a canonical name. The tables
ship as bundled resources extracted from Divinity's live
files; Divinity's own live files win when present beside the
plugin, and a successful `/market import divinity` reloads
them, so a fresh install gets the tables with the prices
(`logic/ItemAliases`).

**Variant books (gaps 19, 20).** Potions price by variant
token (`<POTION_TYPE>_<MATERIAL>`: AWKWARD_POTION,
LONG_POISON_POTION…) — the book keys variants distinctly,
the Divinity import folds the live potions.yml table (181
ALLOWED variants) into the snapshot, and a variant potion
sells as its variant, never as the base. Entity spawners:
exactly BOGGED_SPAWNER and BREEZE_SPAWNER trade as distinct
keys (the live entities.yml's two ALLOWED rows); every other
spawner stays plain SPAWNER. Token grammar is pure
(`logic/VariantTokens`); stack identity/creation lives in
`command/VariantItems`, and every door (parity, legacy, hub)
keys held items through it.

**Sell rules (gap 22).** Material sells honour Divinity's
LIVE configuration, as config (`sell-rules.*`) with Divinity's
live values as defaults: damage scaling ON (a damaged item
sells pro-rata by remaining durability —
`logic/DurabilityMath`), named/lored items refused ("…is
named or lored."), enchanted items refused ("…is
enchanted."). One valued flow prices every door: stacks are
valued one by one (`command/SellInspector`), the priced judge
(`judgeSellPriced`) slices the daily cap proportionally at
the stack average, consumption walks in valuation order,
and `executeSellPriced` credits exactly the consumed units'
re-valued total. `/sellall` and the hub skip refused stacks
and SAY so (a skipped count rides the prompts).

**Admin surface (gaps 10, 11, 12, 13).** `/esetvalue`
(esetprice) and `/esetstock` (esetquantity) aim the book acts
at enchant keys. `/banitem` / `/banenchant` are Divinity's
ALLOWED toggle as an operator act: a banned key keeps its
book line, has no quote, and does not trade (the gate names
the ban); persisted in the book, replayed by the rebuild
(BAN_SET), two-step confirm for players, direct for console.
`/reload` and `/save` take Divinity's type argument
(materials|enchants|potions|entities|experience|config|all):
save flushes the book/config to disk, reload re-reads them
(the market types name slices of the one book; config
re-reads config.yml and re-applies the live settings).
Balance admin gains Divinity's self forms — a player may
omit the target (`/editbal <amount>`, `/setbal <amount>`,
bare `/clearbal`) and the act lands on themselves; console
must name a target and executes directly.

**Small doors (gaps 16, 17).** `/ping` answers "Pong!".
`/ehelp` (alias de) is Divinity-shaped help over
`logic/HelpIndex`: paged listing, one command's entry by
name or alias, or a term search.

**Placeholders (gap 18).** When PlaceholderAPI is present
(softdepend; it is installed on both Argutus servers), the
plugin registers Divinity's `%de_*%` expansion
(`hook/DePlaceholderExpansion`): player/raw balances,
balance math, money formatting, material sell/buy values,
stock and stack size, enchant stock, XP values, the three
hand values, material/enchant inflation and quantity
aggregates, and the market/economy enabled + world forms.
The arithmetic tail grammar is pure (`logic/PlaceholderMath`).
Argutus has no per-world gates (I-4 stands): enabled worlds
are all worlds, disabled worlds are none.

**Cosmetics.** `/baltop` gains Divinity's server-total line
and the caller's own position line; tab completion suggests
`max`/`all` at amount positions and the search order words
at the order position.

**Corrections this section makes.** §M13's "ehelp is the
only unported surface" claim and its "a Divinity-shaped
command line parses identically" claim are corrected in
place (both were wrong behind the audit's 23 gaps). §M19's
"Divinity accepted max (and all)" is corrected in place:
the jar's sell bytecode checks the `max` word only; `all`
is an Argutus superset, kept deliberately. §M15/§M13's
held-item description of `/esellall` is corrected to
Divinity's whole-inventory scope.

## §M21 The modded-item registry scan (0.4.1)

**The gap (Tyler, 2026-12-07).** The book is seeded from
DivinityEconomy's tables, and Divinity is a vanilla plugin:
its materials table names no modded item. On the hybrid
(Mohist/Youer) server every modded item therefore stood in
no book entry — the §51.7 reference book could quote it at
the flat scrap default, but it appeared in no tradeable-key
list, no price feed, no book surface at all. The market had
never accounted for the mods. Tyler's order: a scan,
runnable on command AND at server launch, that checks for
all items that are not vanilla and adds the missing ones to
the market for that server.

**The seam (`logic/ModScanMath`, pure).** Registry keys in
(canonicalised through ItemKeys — the one identity rule),
the book's keys and the banned set in, the keys to add out.
A key is added exactly when: it is NOT vanilla (after
canonicalisation it still carries a non-minecraft
namespace); it is NOT already priced (no snapshot, table,
imported-basis, or earlier-scan entry — the scan NEVER
overwrites an existing price); it is NOT banned (the §M20
ALLOWED toggle outranks the scan); and it is NOT a
variant-token duplicate (a candidate whose path is a §M20
variant token the book already carries — a mod-registered
BOGGED_SPAWNER against the book's BOGGED_SPAWNER token —
would split one item family's market across two keys; the
token entry already prices that family). Output is sorted
and duplicate-free, so the scan is idempotent by
construction: a second run's book set already contains
everything the first added.

**The act (`MarketService.scanModdedItems`).** Each missing
key is seeded into the book's SCANNED BASIS (a persisted
book map, `scanned-basis` in market-book.yml) at config
`market.modded-seed-price` (default 1.0 — the §51.7 scrap
precedent), carrying the reference book's standard seed
stock (100) and elasticity (0.5): from the seed on, the
entry prices through the same anchored mimic curve as a
reference entry and drifts with trade. Basis precedence for
a modded key: admin override → imported Divinity basis →
config reference table → scanned basis → flat default. The
store's `addScannedEntries` is putIfAbsent — the second
lock on the never-overwrite door, and the exact operation
the rebuild's MODDED_SCAN replay applies. A non-positive
configured seed falls back to 1.0 (a scan never seeds a
worthless entry). A run that adds entries saves the book
and writes ONE hash-chained MODDED_SCAN event (actor,
added count, seed price, and the entries table the rebuild
replays — and the §M16 relay sync replicates, so a scan on
one instance seeds the sister's book too). A run that adds
nothing commits nothing and writes no event: the log
remembers acts, not no-ops.

**The doors.** `/market scan` — admin permission (the same
`argutusmarket.admin` as every other /market admin act),
player or console, in every lifecycle state (seeding the
book is bookkeeping, not a trade, so the door gate does not
apply). It announces the added count, up to ten example
keys, and "and N more"; a nothing-to-add run says exactly
that. The startup leg (config
`market.scan-modded-on-startup`, default TRUE — Tyler asked
for the launch behaviour) runs once at enable: the host
gathers the registry from the Material table (the item
registry a Bukkit-family server exposes; on Mohist/Youer
mod registration is complete by the time any plugin
enables, and modded items stand in it under their own
namespaces). One console line reports the run even when it
adds 0 — on a vanilla server it provably adds nothing,
because every registry key there is minecraft:-namespaced.
The startup scan is wrapped so a scan exception logs a
warning and the plugin still enables.

**Reach.** Keys are the full registry keys (namespace:path)
through the existing ItemKeys canonicalisation — the §51.7
identity — so /buy, /sell, the GUI hub, /search, the price
feed, and the placeholders all reach the new entries with
no door changes: every one of those surfaces already reads
`tradeableKeys()` + `bookQuote`, and scanned keys join
`tradeableKeys()`. The Divinity-format export iterates the
same list on the snapshot cadence; its materials table
stays vanilla-only by its documented §M16 design (Divinity's
format is a vanilla-material table — reference-book modded
keys were never exported either), and the NPCs price hook
prices modded work through its own §51.7 reference basis,
unchanged. Entries land in the shared book: on the vanilla
server the new keys are inert (the items cannot be held
there) — the accepted shape, per Tyler's "for that server"
framing.

## §M22 The daily sell cap's scope (0.4.2)

The §51 daily sell cap (`backup-market.daily-sell-cap`,
400) exists for exactly one purpose: in OUTAGE, sales settle
in backup credit — IOUs the market prints against a Divinity
return that hasn't happened — and the cap bounds how much of
that IOU one player can earn per day. It was written as a
brake on outage credit, and its config comment always said
so ("max ledger credit one player can earn selling into the
backup per day").

Through 0.4.1 the cap LEAKED out of that scope. Every sell
judge applied the headroom check regardless of the money
leg, and every sell execute fed the sold-today counter
regardless of the money leg — so in standalone/PROMOTED
(real money) a player's ordinary selling filled the counter
and then sliced and finally refused their real-money sales
at 400/day. DivinityEconomy, the parity target, has no daily
sell cap at all. Hit live 2026-12-07: Tyler ran a /sellall
in standalone, then /sell refused with "Daily sell cap
reached (400 credit/day)."

The rule from 0.4.2, held in ONE place so the sites cannot
drift again: `MarketService.dailySellCapHeadroom` is the
only road to the cap. It returns the §51 headroom for a
backup-credit sale (state OUTAGE) and unbounded headroom
for a real-money sale (every other state). All four sell
judges consult it — items (`judgeSell`), individually
priced items (`judgeSellPriced`), XP (`judgeXpSell`, whose
all-or-nothing refusal shape is unchanged), and enchants
(`judgeEnchantSell`). The three sell executes feed the
sold-today counter ONLY on the backup-credit leg
(`if (!real) store.addSoldToday(...)`), so a real-money
/sellall leaves the outage brake fully unspent — a sister
instance entering OUTAGE reads a counter the real-money day
never touched (the counter replays from the events'
sold-today-after exactly as before, and real-money events
now record the unchanged value).

Nothing else moved: the cap value is still 400, the slicing
and refusal behaviour for backup-credit sales is
byte-identical (same messages, including the XP
all-or-nothing wording), and no other limit (per-trade
maxQty, federation influence caps, anything in other
plugins) was touched.

## §M22b Bare-path item resolution (0.4.2, second half)

Tyler's second order of 2026-12-07: "Make it so you don't
need to put the prefix name, but you can if you want."
Modded items live under namespaced registry keys
(`modid:item_path`), and every door matched only the FULL
key — trading a modded item meant typing its namespace.
Item arguments now resolve through `logic/ItemResolve`,
in this precedence (the doors' law):

  1. the canonical full key (ItemKeys.keyOf, when it names
     something real — a material, a variant token, a priced
     book line, a modded key);
  2. Divinity's alias table (§M20 GAP-21) — a CURATED
     mapping, chosen by Divinity or the operator for that
     exact spelling;
  3. the bare path: the book's keys whose path segment
     (after the colon) equals the typed token.

The alias table outranks the bare path deliberately: a
curated mapping is an explicit statement about a spelling,
while a bare path is a guess from the registry — a mod
registering `somemod:totem` must not hijack the alias
`totem` → TOTEM_OF_UNDYING. The match is case-insensitive,
with spaces and underscores as equivalent separators (the
Divinity alias grammar is spaceless, registry paths are
underscored; the player shouldn't need to know which).
Exactly one candidate resolves. More than one is AMBIGUOUS:
the door refuses, naming the candidate full keys ("gear
is ambiguous — did you mean neomod:gear or
othermod:gear? Type the full name.") — never a silent
pick. In /sellall an ambiguous token in either list stops
the whole sale (in an exclusion list a silent miss would
fail to protect the item — GAP-7's lesson, one level up).
Zero candidates is today's unknown-item refusal,
unchanged. Vanilla keys carry no colon — their path is
the whole name and step 1 claims every real one — so
vanilla behaviour is identical. The bare-path candidate
set is the book's tradeable keys minus the XP and enchant
keys, which belong to other desks.

The doors: /buy, /sell, /value, /information, /setvalue,
/setstock, /banitem, the /sellall lists, and the legacy
/backupmarket price|buy|sell — all through the one seam.
Tab completion (both command classes) suggests a key when
the typed prefix matches the full key OR its path segment;
the suggestion inserted is always the FULL key, so the
executed command is unambiguous, and no key is suggested
twice. /search needed no change: its needle is a substring
filter over full keys, which already subsumes path
matching ("gear" is a substring of "neomod:gear"). The
GUI hub parses no typed item names (it renders the book
as a grid), and the %de_*% placeholder resolver is an
operator-config surface, not a player door — both
deliberately untouched.

## §M23 Curve-integrated settlement — the money-printer fix (0.4.3)

Audit B1 (2026-12-07, CRITICAL): in standalone mode — the
shipped default — every trade settled its whole quantity at
the PRE-TRADE quote, and the shadow moved only after payment.
With buy/sell scales both 1.0, a sell→buyback round trip over
the same items profited ≈4,047 per 640-unit cycle at the
reference seed, repeatable forever: the economy did not
conserve money across a trade cycle. Tyler's ruling
(2026-12-08): price the impact INTO the trade, and hold the
fix to a conservation test — the sum of balances after a
closed cycle must equal the sum before, faucets aside.

**The settlement rule.** A trade of n units settles for the
integral of the item's own anchored curve over the shadow
travel the trade causes: ∫ anchorPrice × (anchorQty/q)^e dq
from the current shadow to the post-trade shadow (a sell
adds n; a buy draws n down — the curve below the book's
display floor is real scarcity pricing, so a book-draining
buy prices its full quantity; the shadow itself still lands
on the floor in the store, exactly as before). Each
successive unit settles at the price the units before it
pushed the curve to. After the trade the shadow price lands
where it always landed: the curve, its anchors, its
elasticity and the shadow's movement are UNCHANGED — only
settlement math changed. The port scales (buy/sell) still
multiply the settled total, so a declared spread remains a
real sink; at the standalone 1.0/1.0 scales a round trip over
the same interval nets exactly zero, and the round-trip
"loss" versus the old flat pricing is the slippage the
trader now eats on their own trade — the difference the old
code minted is simply never created.

**The seams.** `logic/PriceMath.integratedTotal` is the pure
integral (log form at e=1, flat at e=0/degenerate anchors,
finite to a zero shadow for e<1). `store/SharedMarketStore
.curve(key)` exposes the identical anchor selection
`mimicPrice` evaluates — admin override → snapshot entry;
reference basis at the reference seed/elasticity for modded
keys — plus the current shadow, so settlement integrates the
very curve a quote came from. In `service/MarketService`
every judge/execute settles through it: `judgeBuy` (and
`executeBuy`, which re-judges), `judgeSell`,
`executeSellMoney`, the XP desk (`judgeXpBuy`/
`executeXpBuy`, `judgeXpSell`/`executeXpSellMoney`) and the
enchant desk (`judgeEnchantBuy`/`executeEnchantBuy`,
`judgeEnchantSell`/`executeEnchantSellMoney`). A judgement's
unit price is now the settled AVERAGE unit (marginal quotes
remain what `buyUnit`/`sellUnit` display). Durability-valued
(priced) sells keep their per-unit proportions: the priced
core `executeSellPriced` — the one scaling point flat sells
also settle through, via `executeSellMoney` — scales the
caller's total by the ratio (integrated average ÷ flat
quote) at the executed quantity, and `judgeSellPriced`
applies the same ratio at the judged quantity, so confirm
and execution agree whenever the shadow hasn't moved
between them.

**What did NOT change.** The daily sell cap's slicing
mechanics are byte-identical (judges still slice quantity
against the flat marginal unit; the settled total of a
sliced sale now lands under the cap instead of exactly on
it — the cap is a maximum and still binds). Finding B2 (the
aggregate cap hole) is untouched, deliberately: the executes
gained no new cap re-checks. Player-to-player transfers,
mail escrow, outage settlement of earned ledger balances and
the rebuild's replay of recorded historical totals involve
no market pricing and are untouched. The federation trend
overlay (§M11) is a bounded display adjustment on
`bookQuote`; settlement integrates the local book curve —
follow mode is inert in the shipped configuration, and this
section does not change that.

**Acceptance (MintFixConservationTest, both trees).** The
audit's worked example is dead: selling 640 at the reference
seed settles for 3,440.59 (the integral), the buyback costs
exactly the same, net zero. Sell→buy and buy→sell round
trips conserve exactly (tolerance 1e-6, declared in the
test) across items, the XP desk and the enchant desk at
quantities 1–640; a full-drain buy→sell round trip LOSES
the scarcity tail (≈ −190 on the audit's book); an
interleaved two-player multi-desk sequence returns the
total money and every shadow to their starts; under a
0.9 sell scale the round-trip loss equals the spread on
the sell leg to 1e-4 — the spread is the only sink.

## §M24 The faction purchase tax (0.4.4)

Tyler's ruling, 2026-12-11: "actor location tax does still
apply, add a tax to the market for factions?" / "if you are in
a faction you pay a small fee for the market purchases?" —
buying ITEMS while standing in a faction's claimed territory
carries a small fee on top of the price, paid into that
faction's treasury. It is a location tax, not a membership
tax: the claim owner where the buyer stands collects, whoever
the buyer is. Wilderness purchases are untaxed.

**Rate.** One flat percent for every government in v1 —
`market-tax.purchase-percent`, default **2.0** — with a
per-government override map (`market-tax.rates.<govId>`) so
varying it later is a config change, not a code change. The
one baked-in exception is doctrine: an **Anarchist** state
collects 0 (no state, no tax) unless the operator explicitly
configures a rate for it. Negative configuration reads as 0.
The fee is `round(total × percent)` to cents, half up;
rounding lives entirely inside the fee, so the buyer pays
exactly price + fee and the faction receives exactly the fee.

**Scope.** Item buys only, at every door: `/market buy`,
`/buy` + `/handbuy`, and the GUI hub. **Sells are untaxed**
(Tyler said purchases). **XP trades and enchant trades are
untaxed** — not material purchases. **Backup-credit (OUTAGE)
purchases are untaxed**: the fee is real coin, and paying a
faction treasury real coin out of IOU ledger credit would
mint money; the tax resumes when the market is back on the
real-money leg (MIRRORING modded trades, PROMOTED). The §M23
settlement total itself never includes the fee — curve,
shadow and historical totals are untouched.

**Money order (conservation).** The judge fences price + fee
against the balance together and the confirm prompt shows
both ("for 100.0 + 2.0 market tax to Argutus"). Execution
makes ONE withdrawal of the grand total, then pays the fee
leg into the faction treasury through the reflective
Factions seam. If that leg fails — Factions gone mid-trade,
treasury refused, no collector wired — the fee **refunds to
the buyer** and the purchase stands at the bare price: never
blocked after the money moved, never destroyed (the
Companies LOW-6 pattern). The completion message names the
fee and the collecting faction, or the refund.

**The seam.** `hook/FactionsHook`, house pattern, the
market's first Factions dependency — reflective softdepend,
transient absence retried, signature failure hard-cached
with a distinguishing log line. The treasury leg is
unitary-aware exactly as NPCs §82 wired it (fresh-apply the
shared record, refuse-don't-guess on apply failure, write
through after), so a fee collected on either server lands on
the ONE shared faction record. With no ArgutusFactions
installed the fee simply never applies and the market runs
standalone exactly as before.

**Records.** The trade log entry and the TRADE_BUY receipt
(kind 30078 stream) gain additive `tax` / `tax-faction` /
`tax-faction-name` (receipts also `tax-percent`) fields;
`delta` and `balance-after` already include the fee, so the
log reconciles and rebuild replay reproduces the entry
exactly. Old readers ignore the new fields; old receipts
replay as before.

**Surfaces.** Confirm prompts (both text doors, GUI confirm
tile with grand total), completion messages, the
insufficient-funds refusal, quote doors (`/market info`,
`/information`, `/value`, `/search`) and the GUI
board/quantity headers all name the fee where one applies.
Unit-quote placeholders remain the pre-tax book quote, as
they are everywhere else.

**Acceptance.** MarketTaxMathTest (rate resolution:
flat default, anarchist zero, wilderness zero, override
wins incl. anarchist, negatives clamp; cent rounding) +
PurchaseTaxTest (fee judged and fenced with the price,
collection conserves with one withdrawal, failed/unwired
collection refunds and the purchase stands, wilderness is
the pre-tax trade exactly, backup-credit buys untaxed) —
285/285 both trees (274 pre-existing + 11 new).

## §M25 The market-maker reserve fund (0.4.5)

No burned money (Tyler, 2026-12-11: "never let the money just
disappear / make it go where it is meant to go"). The system
shop's buy sink and sell mint are a deliberate pair with no
named counterparty; the reserve names it. **Every buy's price
leg credits the reserve; every sell's payment debits it** — all
six executes (item buy, item sell priced core, XP buy/sell,
enchant buy/sell), so player money + reserve is conserved
exactly and no coin appears or disappears unnamed. The §M24
purchase-tax leg is NOT reserve money (it already goes to its
faction). Two signed balances, one per money leg
(`reserve-real` / `reserve-backup` in the shared book, additive
keys): backup-credit IOU never mixes with real coin.

**Floor: none, by design.** The reserve starts at 0 and may go
negative; a negative reserve is exactly the net coin the market
maker has issued. A zero floor was assessed and refused: it
would block the first sell ever (reserve starts empty), or
require seeding the reserve with invented coin, or partial-pay
sells — each breaks conservation, the curve, or settlement, and
no design number may be retuned to make room for it. The
reserve is accounting, not a gate: prices, curve, shadow,
scales, caps and §M23 settlement math are byte-untouched, and
the §M23 conservation acceptance stands as written (a round
trip now also returns the reserve to its start).

**Records.** TRADE_BUY/TRADE_SELL receipts gain additive
`reserve-after` / `reserve-leg` fields; rebuild replay applies
the recorded after-value, old receipts replay as before (reserve
0). **Surfaces.** `/market status` and the GUI hub balance lore
announce the reserve and the rule ("buys credit it, sells debit
it; negative = net issued"); per-trade messages are unchanged
(the receipt is the per-trade record). **Acceptance.**
ReserveFundTest (buy credits / sell debits / round trip
conserves player+reserve; sell-first goes negative unblocked;
tax leg excluded; backup leg separate; book persistence).

## §M26 Uniform purchase-tax rate + outage tax owed (0.4.6)

Tyler (2026-12-11): "caesar sets his rate based on how his
faction type works" + "make sure the npcs pay it as well" +
"fix them" (outage escape). The §M24 flat 2% is retired.
**Rate:** the uniform rate by faction type — fascist 10%;
monarchy/junta/theocracy/feudal/technocracy/republic/
collective 5%; oligarchy 1%; anarchist/warband/wilderness/
unknown 0. **Single source:** ArgutusCompanies config
`climate.<government>.tax-rate`, read live by the host at
judge time; the MarketTaxMath table only mirrors the shipped
defaults for standalone operation. Legacy
`market-tax.purchase-percent` / `market-tax.rates` are
deprecated, ignored, warned once. Warband drops 2% -> 0.

**Outage tax owed:** a backup-credit buy now judges the fee
at the uniform rate, shows it in every confirm (text doors,
GUI arm lore: "+ X market tax owed to F, collected when real
money returns"), and records it as a debt in the buyer's
shard (`tax-owed`, merged per collector faction) instead of
charging IOU credit into a treasury (which would mint) or
waiving it (which burned the faction's due). Collection:
settlement sweep post-deposit (and on sweep cadence while
debts remain), and at the next real transaction (real buy
collects first; real sell collects after deposit). Partial
collection lands what the real balance covers; the remainder
stays owed. Collector failure refunds the withdrawal, debt
stands. Receipts gain additive `tax-owed` fields; collection
emits a TAX_OWED_COLLECTED receipt. Money is never minted
or burned by this path.

**NPC-pay audit:** NPC citizens/companies have no Market buy
door — every executeBuy caller is a player door (text, parity,
GUI) judged at the buyer's location; NPC market activity runs
through NPCs/Companies exchange surfaces, taxed at the uniform
rate in that slice (NPCs 1.5.63). No NPC escape exists in this
tree; if an NPC buy door is ever added it must pass a
PurchaseTax context like every player door.
