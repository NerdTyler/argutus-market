# Argutus Market 0.1.2 — BUILD NOTES

Staged only. No push, no deploy, no live-server contact. Two
defects, both found by 0.1.1's first live night in mirror mode on
Tyler's two servers; everything else is the verified 0.1.1 design
(the two source trees still differ only in the plugin.yml version
line; versions are 0.1.2 / 0.1.2-hybrid1 in pom + plugin.yml).

## Defect 1 — blocking Nostr I/O on the server thread

**What live operation showed:** watchdog thread-dumps on BOTH
servers caught the main thread parked inside the market's
periodic task. The minute tick ran on the SYNC scheduler and two
of its passes reach the relay transports: `publishFeed()` →
`PriceFeed.maybePublish` → `WebSocketTransport.publishTo`, and
`federationTick()` → `fetchGiftWraps` / `publish` /
`UpstreamBook.fetchBook` — all of which wait on
`CompletableFuture.get(timeout)`. Every cycle could stall the
server thread for the sum of the relay timeouts. Receipts had
the same disease on a second path: `NostrEventLog.append` is
called from command handlers and the tick, and its body did the
chain-resume FETCH and the publish inline, on the caller.

**The fix — structural, not hopeful:**

- An **executor seam** in both transport consumers.
  `NostrEventLog` and `PriceFeed` gained constructors taking a
  `java.util.concurrent.Executor`; the whole blocking body
  (resume + chain assignment + sign + publish for receipts;
  sign + publish + bookkeeping for the feed) runs inside the
  dispatched task, never on the caller. The pre-existing
  constructors delegate to a same-thread executor and remain
  for tests/embeddings — production wiring always passes the
  real executor.
- `ArgutusMarket` owns a **single-thread daemon executor**
  ("ArgutusMarket-Nostr") and passes it to both consumers.
  Single-threaded on purpose: dispatched receipts keep
  submission order, and the hash chain is assigned inside the
  task, so chain order survives the move off-thread intact.
- The **scheduler split**: the sync minute tick now keeps only
  in-memory/local-file work (lifecycle `evaluate`, settlement,
  `snapshotPass`, balance sweeps). A second,
  `runTaskTimerAsynchronously` timer runs `publishFeed` +
  `federationTick` — the only two passes that reach a transport.
  The profile publish at enable dispatches through the feed's
  executor like everything else.
- `onDisable` drains the executor with a 10-second bound
  (then `shutdownNow`): queued receipts get their chance; a
  wedged relay cannot hang a shutdown. The file log already
  holds every act regardless.
- Concurrency hygiene the move required: the
  `SharedMarketStore` book methods the async paths touch
  (`load`/`save`/`reloadBookIfChanged`, `latest`, `snapshots`,
  `recordSnapshot`, `reseedShadow`, `mimicPrice`,
  `mimicPriceWithQty`, `shadowQty`, `adjustShadow`,
  `tradeableKeys`, the seed marker) are now `synchronized` —
  method-level exclusion between the async passes and
  main-thread trades/quotes. `FederationService` already kept
  its maps in `ConcurrentHashMap`s (its trend inputs always
  arrived from trade threads), so it needed no change.
- Bounded transport timeouts are unchanged (10s relays, 20s
  bunker RPC) — they now bound an async thread's wait, not the
  server's.

**Pinned by test** (`AsyncDispatchTest`, 4 tests): with a
capturing executor, `append` and `maybePublish`/`publishProfile`
touch the transport ZERO times — not even the resume fetch —
until the queue drains; after draining, publishes land in order
and the receipt chain still links (seq 1 → 2, prevId = prior
id). Same-thread-executor variants pin the synchronous
test/embedding behaviour the older suites rely on.

## Defect 2 — snapshot diagnostics lie and spam (priceless Divinity)

**What live operation showed:** on the hybrid server,
DivinityEconomy is UP, but its `materials.yml` carries
ALLOWED+QUANTITY and NO PRICE fields (pre-existing
Divinity-on-Mohist behaviour; the file has been priceless since
November — not this plugin's bug and not fixed here).
`DivinityEconomyPort.parse()` therefore yields zero entries,
`liveEntries()` is empty, and 0.1.1's `snapshotPass` logged
"DivinityEconomy unreachable" EVERY minute — wrong diagnosis
(Divinity is up; its table is empty) and endless spam — while
the shared store already held the sister instance's full
snapshot and the book was fine.

**The fix:**

- `snapshotPass` now carries a **diagnostic state**
  (NONE / OK / UNREACHABLE / EMPTY_TABLE) and logs ONLY on
  entering a condition and on recovery:
  - Divinity absent → the original "unreachable … keeping the
    previous snapshot" line, once.
  - Divinity present, price table empty → the honest line,
    once: "DivinityEconomy is up but its price file carries no
    priced entries on this server — nothing to snapshot; the
    shared book stands (latest snapshot: day N)."
  - Prices recording again after either condition → "snapshots
    resumed", once, alongside the usual per-day snapshot line.
- The pass **reloads the shared book before judging**
  (`reloadBookIfChanged`), so the day-guard sees the sister
  instance's snapshot: when the shared store already holds
  today's snapshot, mirroring is satisfied silently — no log,
  no complaint — and the state stays MIRRORING.
- The two other shared-book readers got the same discipline:
  `ArgutusMarket.publishFeed` reloads before building quotes
  (the feed now provably publishes the SHARED book, not a local
  view), and `/market status` reloads before reporting the
  book's item count and snapshot day.

**Pinned by test** (`SnapshotDiagnosticsTest`, 4 tests): the
hybrid condition (live port, empty table, sister snapshot in
the shared store) logs the empty-table line exactly once across
five passes, never says "unreachable", stays MIRRORING, and
`bookQuote` still prices off the sister's snapshot; a same-day
sister snapshot satisfies the pass with zero log lines; the
unreachable condition logs once and its recovery announces
once; priceless→priced recovers with one announcement.

## Tests

**102/102 green in BOTH trees** (vanilla Paper 26.3 under
JDK 25, hybrid 1.21.1 under JDK 21): the 94 of 0.1.1 unchanged,
plus `AsyncDispatchTest` (4) and `SnapshotDiagnosticsTest` (4).

## Honest notes / awkward bits

- With async dispatch, `NostrEventLog.append` returns null
  (the event exists once its task runs). No production caller
  depends on that leg's return: `MarketService.emit` discards
  it, and `CompositeEventLog`'s primary is the file log, which
  still appends and returns synchronously on the caller.
- `NostrEventLog.replay()` still fetches on its caller's
  thread. That is the admin `/market rebuild` path — outside
  the two defects' scope, knowingly left as-is.
- The snapshot diagnostic state is per-instance memory: a
  restart re-announces the current condition once. That is
  deliberate — one line per boot is information, not spam.
- SPEC gained two paragraphs (§M7 snapshot diagnostics, §M9
  threading) recording exactly the behaviour above; no design
  numbers, surfaces, or rules changed.

## Staged artifacts

- `ArgutusMarket-0.1.2.jar` (vanilla, Paper 26.3)
- `ArgutusMarket-0.1.2-hybrid1.jar` (hybrid, Paper 1.21.1)
- `SHA256SUMS.txt`
