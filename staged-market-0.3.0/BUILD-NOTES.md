# ArgutusMarket 0.3.0 — BUILD NOTES

**What this is:** Tyler's orders of 2026-12-06, in four parts —
(1) **decouple the plugin from DivinityEconomy and use the Nostr
relays** (19:26), (2) **cross-server mail** by npub and username,
items allowed (19:31), (3) the **try-and-warn** item rule for
cross-version attachments (19:33), (4) **zero-effect migration
acceptance** for players AND NPCs (19:35) — plus (5) the **mail
compensation ruling** (19:43): sender-funded crossing insurance.
SPEC §M16 (decoupling + sync + export) and §M17 (mail) are the
design record; README rewritten to match.

**Verification (builder's own builds):** full suites green in
BOTH trees — **181/181** each (130 pre-existing + 51 new:
ProviderDecisionTest 5, DivinityFilesTest 3, DivinityExportTest
3, MailItemsTest 12, StandaloneModeTest 7, RelaySyncTest 7,
MailServiceTest 14). Vanilla tree: JDK 25 / paper-api
26.3.build.262-stable; hybrid tree: JDK 21 / paper-api
1.21.1-R0.1-SNAPSHOT. Sources byte-identical across trees
except the plugin.yml version line, as always. **Nothing in
this staging was deployed, pushed, or run against a live
server.**

## 1. Decoupling (§M16)

- **Economy modes.** `market.economy-mode: standalone`
  (default) vs `legacy-mirror` (the exact 0.2.0 wiring, kept
  working). Standalone: the state pins to PROMOTED at boot,
  balances seed from the books into live accounts
  (`STANDALONE_START`), the plugin registers as the Vault
  Economy provider, and **no code path reads Divinity on any
  tick** — a counting-source test proves zero Divinity reads
  after the one import across evaluate/snapshot/balance-sweep/
  settle-sweep and a real trade. `snapshotPass` is
  MIRRORING-only by construction; the Divinity port is only
  constructed in legacy mode.
- **Provider conflict, never a silent hijack.** A pure
  decision (`ProviderDecision`, unit-tested): no foreign
  provider → REGISTER (High); foreign provider +
  `market.take-over-economy: true` → TAKEOVER (Highest, loudly
  logged); foreign provider without take-over → BLOCKED — no
  registration, the market opens read-only, and every money
  act refuses naming the conflict and the remedy.
- **One-time import.** `/market import divinity [force]`
  (admin, two-step) is the only Divinity read left in
  standalone: materials → today's price snapshot, enchants →
  the persisted imported basis, userdata balances (YAML with a
  balance-shaped field; anything else reports "not readable",
  never guesses) → the balance book, and in standalone also
  live accounts at once. It refuses over a book that already
  holds player money unless forced, and it is event-logged
  with its full payload (`DIVINITY_IMPORT`) so rebuilds replay
  it exactly. **Import fidelity is tested: the seeded book
  quote equals Divinity's table quote for fixture items, in
  both trees.**
- **plugin.yml:** `depend: [Vault]`; DivinityEconomy is
  `softdepend` (load order only). Standalone does not need it
  installed.

## 2. Relay sync (§M16)

The §M9 receipt stream IS the sync payload — no parallel
stack. `sync/RelaySyncEngine` flushes the local file log's
events to `nostr.relays` (kind 30078, market identity),
applies peers' events through the same `MarketRebuild`
applier the rebuild tool uses, routes MAIL_*/DIRECTORY_UPDATE
events to the mail service, and exchanges `sync-state-<instance>`
announcements (peers visible in `/market status`). Every
applied event is signature-verified, chain-id-verified, and
author-checked (own identity ∪ federation members in good
standing ∪ `nostr.trusted-pubkeys`); application is
idempotent by event id behind a durable cursor
(`sync-cursor.txt`: applied set, published watermark,
last-applied timestamp); reconnect backfills since the cursor.
**Privacy fence, tested:** balance/ledger events ride ONLY
the operator's sync relays; the public feed relay set provably
never sees a BALANCE_SNAPSHOT, a player UUID, or a balance
amount. All transport I/O runs on the async sync tick
(`sync.interval-seconds`, default 45) — the 0.1.2 law holds.
`market.sync-transport: shared-store` keeps the 0.2.0
transport working as fallback; the local store remains each
instance's cache either way.

## 3. Mail (§M17)

- `/mail inbox|read|claim|send`, `/market mail …` alias,
  `/market linknpub|unlinknpub`. Mailbox per UUID, deliverable
  on any connected instance. Composing is two-step: draft →
  attach (money / hand / fund) → confirm. Attached items leave
  the inventory into the draft's escrow at attach time;
  cancel/quit/refusal hands them back.
- **Transport:** the payload is NIP-17 gift-wrapped TO THE
  MARKET IDENTITY ITSELF (the fleet shares one identity) over
  the sync relays — a test asserts the body string and the
  recipient UUID appear NOWHERE in published relay JSON.
  Receipt events carry metadata only. Local outbox with retry
  on the courier tick; delivery/claim acks as events; claims
  that outrun their wrap are held as pending claims and
  applied at filing. Money pays exactly once, items deliver
  exactly once (tested, including replayed claim events
  applied on a sister instance — marking only, never a second
  payment).
- **Directory + linking:** UUID ↔ username ↔ optional npub,
  synced via DIRECTORY_UPDATE. `/market linknpub` mints a
  10-minute one-time code; control is proven by a NIP-17 DM
  from that npub to the market npub (wrong sender, wrong code,
  and expired challenges all tested and rejected). **No nsec
  is ever asked for or accepted.** Linked players get arrival
  notifications (config `mail.notify-linked`, default ON) —
  notification content only, never the body (tested).
- **Expiry** (config `mail.expiry-days`, default 30): money
  refunds to the sender, items return as a return mail, the
  unspent fund goes home — exactly once, fenced by the
  expiry-processed set (tested, incl. replay).

## 4. Try-and-warn items (§M17)

Every attachment is captured BOTH ways at send: the exact
serialized stack + platform tag, AND the portable form
(registry key, count, enchants as (key, level), name/lore
plain text, damage as a fraction of max durability,
unbreakable, generic components by key). Claim plans:
**EXACT** (platform match, or a plain item — key+count is its
exact form), **COPY** (base key exists: rebuild from the
portable form; the claim UI offers the choice — copy now vs
keep the original for its origin server — and taking either
spends the claim exactly once), **HELD** (base key missing:
no copy, no substitution; escrow warning names the item and
where it can be claimed exactly). Losses are always reported
BY NAME at claim (crossing report), and attaching a
component-bearing item warns at send time. All of it is
unit-tested: portable capture, reconstruction all-present,
one-enchant-missing (loss named + valued), base-key-missing,
claim-choice exactly-once in the service's fences.

## 5. Compensation — sender-funded crossing insurance (§M17)

The system NEVER mints compensation money. Valuation is pure
and book-based (tested): lost enchant = enchant-book quote ×
levels; lost item = item-book quote × count; unpriced →
reference/scrap basis; an unmappable component is named at
value 0 (no book existence). At send, the estimated total
loss (item + all enchants, per attachment) is printed with the
attached coverage; `/mail attach fund` with no amount defaults
to the full estimate; the fund escrows from the sender at
confirm exactly like a money attachment. At claim, per item:
(a) copy as-is, (b) copy + per-part compensation up to what
the fund still holds — the screen shows covered vs uncovered
BEFORE the two-step confirm, and states that taking money
settles the whole item (original spent) — or (c) decline and
keep the escrow. A held item settles for its book value from
the fund, or stays. The fund is shared across a mail's items
(first settled, first covered); partial claims leave the
remainder attached; the unspent remainder returns to the
sender when the mail completes or expires (`MAIL_FUND_RETURN`,
exactly-once, replay-safe — all tested: covered-part payouts
capped at the fund, settle-for-zero refused so an original is
never burned for nothing, per-item settlement, refunds on
claim and on expiry, replayed settle events paying nothing
twice).

## 6. NPCs continuity export (§M16)

In standalone mode the market maintains a Divinity-format
export of its book at `export.divinity-path` (default
`divinity-export/` under the data folder): `materials.yml` +
`enchants.yml` in Divinity's own field shape
(ALLOWED/QUANTITY/PRICE/ELASTICITY), refreshed on the
snapshot cadence, rewritten only when the book moved.
ArgutusNPCs' MarketPriceHook reads it unchanged. Every entry
carries a real PRICE — the export FIXES hybrid's priceless
basis problem. Modded item keys are not exported (Divinity's
format is a vanilla-material table). In legacy-mirror nothing
is written (tested). Export output parses with the port's own
tolerant parser and its prices equal book quotes at export
time (tested).

**The Divinity-only gap list is now EMPTY of named economy
surfaces** — mail was the last one. Only `/ehelp` (a static
help listing) remains unported.

## Honest limits

- **Relay sync is eventually consistent.** Two instances can
  both accept a spend against the same balance inside one sync
  window; application is last-applied-wins per event chain.
  This is the same accepted class as 0.2.0's cross-instance
  settlement race, now bounded by the 45s sync cadence instead
  of shared-file timing. The relays are not a database — that
  is exactly why the local store/cache remains the trading
  truth on each instance.
- **A simultaneous cross-instance claim race** (the same mail
  claimed on two servers inside one sync window) can pay on
  both before the claim events cross. Exactly-once holds per
  instance and under replay; the simultaneous-claim window is
  the documented residual, same class as above.
- **Link challenges are per-instance:** complete a link on the
  server that issued the code (the directory entry then syncs
  everywhere). Challenges do not themselves sync.
- **Mail without relays is local-only:** with no sync relays
  configured (or a bunker identity without DM crypto), mail
  works on the one server and the console says so at enable.
- **Divinity userdata in a non-YAML store** (e.g. a database)
  reads as "not readable": the import then seeds prices only
  and says so in the result — balances must be moved by hand
  in that case. Tyler's Divinity userdata is YAML.
- **Crossed copies are reconstructions, not the item:** modded
  NBT beyond the generic component map does not cross; the
  portable form carries what it carries, losses are named, and
  the exact original remains the only perfect copy. That is
  the try-and-warn rule working as ruled, not a bug.
- **The compensation fund prices from the CLAIMING server's
  book.** Both servers share one synced book, so this is the
  same number in practice; on a book that has diverged
  mid-window, the value shown is the claiming instance's.

## Zero-effect migration checklist (for Gord, per server, one empty-gated restart)

Preconditions: 0.3.0 jar staged; the OTHER server can stay up
throughout — do one server at a time. Backups to take FIRST
(names matter for rollback): copy the server's ArgutusMarket
`config.yml` to `config.yml.pre-0.3.0`, and tar the whole
ArgutusMarket data folder to `argutus-data-pre-0.3.0.tgz`.
DivinityEconomy's data folder is NOT touched by any step.

1. **Final import.** With 0.2.0 still live (or 0.3.0 in
  legacy-mirror), run `/market import divinity force` from
  the console-side player with admin. (FORCE is required: the
  mirroring era's sweeps already filled the balance book, and
  the unforced import refuses over a non-empty book by
  design.) Expect the result line: N item prices, M enchant
  prices, K player balances, balances read = yes.
2. **Verification diff.** (a) Sum the import's balances
  against a sum of Divinity `userdata/*.yml` balances — equal
  to the cent. (b) Spot-check 3 players: Divinity userdata
  balance == `/balance` after import. (c) Book size: imported
  price count vs Divinity materials.yml priced-entry count;
  enchant count vs enchants.yml. (d) Quotes: `/information
  DIAMOND` (and 2–3 staples) == Divinity's last table quotes.
  Any mismatch → stop; do not flip.
3. **Configs.** In ArgutusMarket `config.yml` set:
   `market.economy-mode: standalone`,
   `market.take-over-economy: true`,
   `market.sync-transport: nostr`, `nostr.relays` includes
   wss://relay.berberian.us (already set for receipts),
   `shared-store.path` → a PER-INSTANCE local directory (the
   relays carry state now; the two instances must no longer
   share one store directory), `export.divinity-path` → the
   path the NPCs hook reads (or leave the default and point
   the hook at it in the proof step). Replace the
   ArgutusMarket jar with 0.3.0.
4. **Remove Divinity.** Move the DivinityEconomy JAR out of
   `plugins/` (to `plugins-retired/`). LEAVE its data folder
   in place: it is the frozen import source and the NPCs-hook
   fallback until the export is proven in step 6.
5. **Restart, empty-gated.** `rcon list` must show 0 players
   in the same command chain as the restart; abort if anyone
   is on.
6. **Post-boot proofs.** (a) Console: "STANDALONE mode" line,
   no provider-conflict SEVERE; Vault provider =
   ArgutusMarket (`/vault-info`-equivalent or a Vault consumer
   answering). (b) `/balance` answers for a spot-checked
   player with the step-2 amount. (c) `/information DIAMOND`
   == the pre-swap quote from step 2(d). (d) NPCs hook: an
   NPC price read returns non-null against the EXPORT (check
   `materials.yml` exists at the export path with PRICE fields
   populated, and the hook's pricing works in game/console).
   (e) Mail + market smoke: `/mail inbox` answers; one small
   `/buy` + `/sell` round trip from the console-side player;
   console shows no sync errors after one sync interval
   (45s), and `/market status` shows economy mode standalone
   + the sister instance in the sync peer list once both are
   migrated.
7. **Rollback at any step:** stop the server, move the
   DivinityEconomy jar back into `plugins/`, restore
   `config.yml.pre-0.3.0` and (only if the data folder moved)
   `argutus-data-pre-0.3.0.tgz`, restart. Divinity's data
   folder was never written, so Divinity resumes exactly
   where it left off; any Argutus-side acts since the flip are
   in the Argutus event log for reconciliation.

Repeat per server. After BOTH are migrated and the export is
proven (step 6d on both), the frozen Divinity data folders
can be archived — not before.
