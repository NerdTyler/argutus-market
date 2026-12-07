# Argutus Market

Your market gets a Nostr address and posts its prices where anyone can follow
them — a fresh install is broadcasting its price book on Nostr out of the box,
under its own market identity. Follow the market like a person; its prices are
public, signed, and verifiable.

Underneath, Argutus Market is a survival-grade market for Minecraft servers.
Since 0.3.0 it is **its own economy by default**: it registers itself as the
Vault economy provider, prices from its own book, owns player balances, and
syncs cross-server over Nostr relays. DivinityEconomy — the economy it was
originally based on — is now optional in both directions: a **one-time
import source** (`/market import divinity` seeds prices and balances from
its data files, once, deliberately) and a **legacy-mirror source** for
deployments that have not migrated (`market.economy-mode: legacy-mirror`
keeps the exact 0.2.0 behaviour: mirroring, outage ledger, and promotion
if Divinity dies). In standalone mode Divinity is never read at runtime
and does not need to be installed at all. Every committed act is also
written to a hash-chained, optionally Nostr-published receipt log, so the
whole economy can be rebuilt from its receipts and audited.

**This federates the economy.** One Argutus Market is one server's
economy. Markets that choose to follow one another stop being separate
economies: their trades pour into one shared demand pool, and every member
prices from the *combined* trade volume of the whole federation — a
diamond costs what the federation says it costs, not what one quiet server
happens to think. There is no central server and no master database: each
market keeps its own balances, its own players, and its own books at home,
signs its price feed and trend reports with its own Nostr identity, and
can walk away to its own book at any time. What travels is prices and
trade trends — never balances, never player money. Federation here means
sovereignty pooled by choice: many economies, one market. The store
decides; the events remember.

## What it is

- **The §50 price book** — a shadow-quote engine: live book quote from the
  latest snapshot, then the reference book. Prices follow a supply curve
  (the "mimic" curve) as stock moves. In standalone mode the book is seeded
  by the one-time Divinity import or by config/reference prices; in
  legacy-mirror it snapshots Divinity's live tables.
- **The §51 backup market** — buy/sell against the book. Modded items (any
  namespace, present or future) trade at all times, priced from the
  reference book.
- **Standalone economy (0.3.0, default)** — the market IS the economy from
  boot: Vault provider registration at startup, its own live accounts, no
  Divinity reads on any tick. If another Vault economy is already
  registered, it refuses to hijack it — read-only with the conflict named —
  unless `market.take-over-economy: true` is set deliberately.
- **Survival lifecycle (legacy-mirror)** — MIRRORING → OUTAGE → (SETTLE |
  PROMOTION), unchanged from 0.2.0 for deployments still mirroring.
- **Cross-server by relay sync (0.3.0)** — instances sharing the market
  identity replicate the signed, hash-chained receipt stream over the
  operator's private sync relays: price book, balances, mail state, the
  identity directory. Signatures and chain ids are verified, authors must
  be trusted, application is idempotent by event id, and an outage queues
  locally and flushes on recovery — trading never blocks on a relay. The
  shared store directory remains as cache/fallback (and as the transport
  with `market.sync-transport: shared-store`).
- **Cross-server mail (0.3.0)** — `/mail`: mailboxes per player on every
  connected server, addressed by Minecraft username or linked npub, with
  money and item attachments. Content travels only inside NIP-17 gift
  wraps between market identities. See "Mail" below.
- **Receipts** — every trade, snapshot, settle, promotion, and handback is
  one hash-chained event in a file log, and optionally signed and published
  to *your* relays. `/market rebuild` replays the stream into a candidate
  store and diffs it against the live books; it never overwrites live.
- **An XP market** — experience points are a priced commodity in the same
  book (`/xpbuy`, `/xpsell`), learning its price from real trade volume.

Vault is the only hard dependency. DivinityEconomy is **not** required:
it is an optional one-time importer and the legacy-mirror source, nothing
more. The economy sits behind an `EconomyPort` seam; the shipped default
implementation is the standalone book itself.

## The market's Nostr identity is yours to choose

Three modes, config-selected:

- **AUTO** (default) — the plugin generates its own keypair on first run.
  Zero setup.
- **OWN KEY** — you supply a dedicated keypair's `nsec` in host config/env.
- **BUNKER** — a NIP-46 remote-signer connection string; the key never
  touches the server at all.

**Use a DEDICATED key for the market — never a personal nsec.** The bunker
mode exists for operators who want the key off the box entirely. The plugin
never asks for, logs, or transmits a personal identity key; an `nsec` in
config is read once into the signer and never written anywhere else — not
into events, not into logs (there is a test that proves the secret appears
in no output path).

Two streams, two content rules: the **public feed** carries prices and book
state only — never balances, never per-player trades, never ledger data.
**Receipts** (the full economic events) go only to relays you configure, or
stay in the local file log. Economic data never goes to public relays.

## Start from the Argutus market, or run your own

A fresh install can **seed** its price book once from the Argutus main
market's public feed (the shipped default), so a new market is ready to go
out of the box. From the seed on, the book is yours and diverges freely.
Set `market.book-source: own` to run entirely on your own book, or
`follow` to join the federation properly (below). The choice is never
silent: the config file says it in its header, the console logs it on first
run, and `/market status` shows the current book source permanently.

Consuming the feed sends **nothing** from your server — no balances, no
trades, no telemetry. It is a subscription to public signed events, full
stop.

### Federation: one market, by choice

In `follow` mode, markets form one shared demand pool: each market's price
for an item is computed from the *combined* trade volume of the whole
federation, so prices converge. Trend reports (per-item buy/sell volumes —
never money, never balances) travel as private NIP-17 DMs between market
identities. Joining is automatic: install, and your market's signed join
message registers it with the hub. What keeps open joining safe is math,
not gatekeeping — remote influence on any price is capped per window
(default 5%), each reporter's counted volume is capped, and a behavior
check scores every member's consistency with its own published book;
inflating or inconsistent members are de-weighted, quarantined, and
finally auto-revoked into the hub's denylist. The operator can revoke,
reinstate, force a weight, or lift a quarantine at any time.

## Acknowledgments

Argutus Market stands on DivinityEconomy's shoulders, and it says so
plainly: **thank you, DivinityEconomy.** The market model, the price-book
behaviour, and the player command set this plugin grows from were
DivinityEconomy's first — it ran the economy on the servers Argutus Market
was built for, and it ran it well. The credit for the idea and the basis
belongs to DivinityEconomy and its author. What Argutus Market adds on top
— the Nostr price feed and federation, the signed receipt log, the
cross-server mail — is built in gratitude on that foundation, not in
replacement of its memory.

## Commands

Players keep their muscle memory. Argutus registers the **DivinityEconomy
command set** — `/buy`, `/sell`, `/sellall`, `/handbuy`, `/handsell`,
`/value`, `/information`, `/handinformation`, `/handvalue`, `/balance`
(bal/cash/money), `/baltop`, `/search`, `/sendcash`, the XP market
`/xpbuy` / `/xpsell`, and the enchant market `/ebuy`, `/esell`,
`/esellall`, `/evalue`, `/einfo`, `/ehandvalue` — plus the legacy
backup-market surface `/backupmarket [balance|info|buy|sell]` and its
alias `/market`. Admin: `/editbal`, `/setbal`, `/clearbal`, `/setvalue`
(setprice), `/setstock`, `/market status`, `/market rebuild`,
`/market federation …`.

There is also a **GUI hub**: `/backupmarket` with no args (or `/market
gui`) opens a chest market — paged item grid with buy/sell quotes, a
balance header, sell-hand and sell-all tiles, and views for the XP and
enchant markets — under the same two-step confirm law and the same
trading gate as the text doors (gate off, it opens browse-only).

Collision rule: while DivinityEconomy is installed, *its* registrations
answer the bare names — it is the live economy. Argutus' identical commands
are the understudies; they take over the bare names the moment Divinity is
absent, and the takeover is invisible to players.

## Mail

`/mail inbox|read|claim|send` (also `/market mail …`) — a mailbox per
player that follows them across every connected server. Address mail by
**Minecraft username** or by a **linked npub**: `/market linknpub <npub>`
issues a one-time code the player proves by sending it in a NIP-17 DM from
that npub to the market npub (the plugin never asks for an nsec, anywhere).
Linked players can get a NIP-17 arrival notification — notification only,
never the mail's content. Sending is two-step: draft with `/mail send`,
stage with `/mail attach money`, `/mail attach hand`, `/mail attach fund`,
send with `/mail confirm`. Unclaimed mail expires (default 30 days):
money refunds, items return by mail, unspent fund goes home.

**Items cross best-effort — the try-and-warn rule.** Every attachment is
captured two ways: the exact serialized stack, and a portable form
(registry key, count, enchants by key+level, name/lore as text, wear as a
fraction). On the claiming server, an item delivers exactly where its
platform can read it; where it can't, the recipient is offered a crossed
copy rebuilt from the portable form — with a report naming what carried
and what did not — or can leave the exact original in escrow for its
origin server. If the base item doesn't exist on that server at all, no
copy is offered and nothing is substituted: the item waits in escrow,
with a warning naming it and where it can be claimed. Taking either form
spends the item's claim exactly once.

**Compensation is sender-funded.** What can't cross is valued from the
market's own books (a lost enchant = its book quote × levels; a lost item
= its book quote × count; unpriced = reference/scrap basis). At send time
the sender sees the estimated total loss and can attach a compensation
fund (`/mail attach fund`, defaulting to the full estimate) — their own
coin, escrowed, never minted. At claim the recipient sees each loss, its
book value, and what the fund covers before choosing: copy as-is, copy
plus compensation, or leave the original in escrow. Taking money settles
that whole item. Unspent fund returns to the sender when the mail is
fully claimed or expires.

Named plainly: as of 0.3.0 there is **no Divinity-only economy surface
left** — mail was the last one, and it is Argutus' now. The only
Divinity-named surface still unported is `/ehelp`, a static help listing.

## Building

Two trees, mirroring the Argutus fleet layout (sources byte-identical
except the plugin.yml version line):

- `plugin-vanilla-build/` — Paper 26.3, JDK 25.
- `plugin-hybrid-1.21.1/` — Paper 1.21.1 (Mohist/Youer hybrid), JDK 21.

```sh
cd plugin-vanilla-build   # or plugin-hybrid-1.21.1
mvn package                # tests run as part of the build
```

Requires Vault (provided at runtime). DivinityEconomy is **not** required
— it is an optional one-time import source and the legacy-mirror source.
Configuration lives in `config.yml` — every server-specific value is
config; there are no host paths, secrets, or server-specific values in
the code.

## License

MIT — see [LICENSE](LICENSE). Fork it, ship it, no strings beyond the
license. Everything needed to run and understand it is in this repo: full
source, the design spec ([SPEC.md](SPEC.md)), tests, and example configs.
