# Argutus Market

Your market gets a Nostr address and posts its prices where anyone can follow
them — a fresh install is broadcasting its price book on Nostr out of the box,
under its own market identity. Follow the market like a person; its prices are
public, signed, and verifiable.

Underneath, Argutus Market is a survival-grade market for Minecraft servers.
It is based on DivinityEconomy: while Divinity lives, Argutus mirrors its
prices and balances into shadow books. If Divinity goes down, trading
continues against those books in an outage ledger — and if Divinity never
comes back, the market promotes its books and *becomes* the economy, so
player wealth and every Vault consumer keep working. Every committed act is
also written to a hash-chained, optionally Nostr-published receipt log, so the
whole economy can be rebuilt from its receipts and audited. The store
decides; the events remember.

## What it is

- **The §50 price book** — a shadow-quote engine over DivinityEconomy's
  prices: live price first, then the latest snapshot, then the reference
  book. Prices follow a supply curve (the "mimic" curve) as stock moves.
- **The §51 backup market** — buy/sell against the book. Vanilla items trade
  in ledger mode only while Divinity is down; modded items (any namespace,
  present or future) trade at all times, priced from the reference book.
- **Survival lifecycle** — MIRRORING → OUTAGE → (SETTLE | PROMOTION).
  Balances are swept into a balance book every few minutes. Past the
  promotion threshold (default 24h of continuous absence, or absent at
  startup with books present) the market registers itself as the Vault
  economy, seeded from snapshot + ledger. Promotion is sticky: only an
  explicit admin handback ends it.
- **Cross-server by design** — one shared store directory (price book,
  balance book, outage ledger, promotion state) with per-player shard
  files. Two servers, one book. Settle-once is global, promotion is global.
- **Receipts** — every trade, snapshot, settle, promotion, and handback is
  one hash-chained event in a file log, and optionally signed and published
  to *your* relays. `/market rebuild` replays the stream into a candidate
  store and diffs it against the live books; it never overwrites live.
- **An XP market** — experience points are a priced commodity in the same
  book (`/xpbuy`, `/xpsell`), learning its price from real trade volume.

DivinityEconomy is the foundation — all money is Divinity money, all
baseline pricing derives from Divinity. The economy sits behind an
`EconomyPort` seam so another economy *can* be adapted, but the Divinity
implementation is the shipped reference implementation and the default.
Adaptable by design; based on DivinityEconomy in fact.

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

Named plainly — the one Divinity-only surface with **no Argutus
equivalent**: economy mail (`/readmail`, `/clearmail`), and `/ehelp`. If
Divinity dies forever, those specific surfaces die with it.

## Building

Two trees, mirroring the Argutus fleet layout (sources byte-identical
except the plugin.yml version line):

- `plugin-vanilla-build/` — Paper 26.3, JDK 25.
- `plugin-hybrid-1.21.1/` — Paper 1.21.1 (Mohist/Youer hybrid), JDK 21.

```sh
cd plugin-vanilla-build   # or plugin-hybrid-1.21.1
mvn package                # tests run as part of the build
```

Requires Vault (provided at runtime) and, for the reference economy
implementation, DivinityEconomy. Configuration lives in `config.yml` —
every server-specific value is config; there are no host paths, secrets, or
server-specific values in the code.

## License

MIT — see [LICENSE](LICENSE). Fork it, ship it, no strings beyond the
license. Everything needed to run and understand it is in this repo: full
source, the design spec ([SPEC.md](SPEC.md)), tests, and example configs.
