# Argutus Market 0.1.0 — BUILD NOTES

Staged only. No push, no deploy, no live-server contact. ArgutusNPCs
code was read as the source of truth and never modified.

## What was built

ArgutusMarket 0.1.0 / 0.1.0-hybrid1, two trees
(`plugin-vanilla-build`, Paper 26.3/JDK 25; `plugin-hybrid-1.21.1`,
Paper 1.21.1/JDK 21) with byte-identical sources except the plugin.yml
version line (pom differs only in version + paper-api, as designed).

**Tests: 89/89 green in BOTH trees** (vanilla under JDK 25, hybrid
under JDK 21), including the ported NPCs suites (PriceMath 9,
BackupMarketMath 7, ItemKeys 8), the shared-store suite (15), the
service suite (15), the rebuild drill (2), Schnorr/NIP-44/NIP-17/
bunker/secret-hygiene suites, XpMath (3), BehaviorMonitor (4), and
Federation (10).

## What was ported, what was seamed

Ported faithfully from NPCs §50/§51/§51.7 (branch
`gord/industry-sites`, 1.5.40) with numbers untouched: shadow seed 100,
elasticity 0.5, scrap reference default 1.0, daily sell cap 400,
per-trade max 640, snapshot retention 7, fallback live → snapshot →
reference → flat, per-class access (vanilla outage-only, modded
always). Seams where NPCs reached into itself: MarketPriceHook →
`DivinityEconomyPort` behind `EconomyPort`; Vault balances → the port;
TownStore day → host-supplied epoch day (config `day-zone`); hub GUI →
none (text commands).

A real bug was found and fixed in the port: Bukkit's YAML loader
returns nested sections as MemorySection objects, which silently
dropped the book's shadow/snapshot halves on cross-instance load. The
store now converts sections recursively to plain maps (probe-verified
before/after).

## Rulings applied, in order

1. **Chat trading REMOVED entirely** (cancelled, not deferred). No
   chat seam, no adapter API, no mention in README/SPEC. MarketService
   is the plugin's internal service layer only.
2. **DivinityEconomy is the foundation.** All money is Divinity money;
   the §50 book is a snapshot cache of Divinity prices; reference/scrap
   only for items Divinity never priced. The EconomyPort seam stays for
   adaptation; the Divinity implementation is the shipped reference.
3. **Survival supersedes the no-Divinity-no-market stance** (in part):
   continuous price + balance shadow books (5-min sweep + on-disable),
   outage mode with no expiry, sticky promotion to Vault economy
   provider seeded snapshot + ledger, explicit admin handback only.
   With NO books at all the market still cannot invent prices/balances
   and stays CLOSED — and a price book alone (a federated seed) is
   never a promotion basis; only money history is (guard + test).
4. **Cross-server**: one shared store directory, per-player shards,
   settle flags inside the shard → settle-once is GLOBAL; promotion is
   GLOBAL (shared flag); path is config, default `shared/`.
5. **Nostr hybrid leg**: EventLogPort (append/replay), hash-chained
   events carrying full rebuild state; file log default + Nostr log
   (kind 30078) to owner-configured relays only. The log authorizes
   nothing; `/market rebuild` replays into a candidate, diffs, never
   overwrites; candidate promotion is a separate confirmed act that
   refuses on a non-empty diff. **The rebuild drill is a passing
   test** — scripted history (snapshots, sweeps, outage trades,
   settle, second outage, promotion, promoted-era trade) rebuilt from
   BOTH the file log and a Nostr log against an in-test fake relay
   with real Schnorr signatures; diff empty, promoted flag and live
   balances exact.
6. **Simple promotion of Nostr use**: the market mints an identity,
   publishes a kind-0 profile ("Argutus Market"), and runs a public
   price feed ON BY DEFAULT to built-in public relays (one switch
   off, list overridable). Feed = prices/book state only; receipts
   stay on owner relays/file log. The split is documented in SPEC §M10.
7. **MIT licensing + publish-readiness**: LICENSE in root (Tyler
   Berberian / Argutus), full source/SPEC/tests/example configs in
   repo, clean-clone build instructions in README.
   **Licensing audit**: grep for berberian / IPs / credential-shaped
   strings over the final tree — the ONLY hit is the commented example
   relay line (`wss://relay.berberian.us`) in config.yml, the labeled
   example endpoint the design calls for. No secrets, no real IPs, no
   host paths; config defaults neutral; test keys are single-byte
   vectors.
8. **Identity is the operator's choice**: AUTO / OWN KEY / BUNKER
   (NIP-46), one unified identity for profile + feed + receipts (the
   earlier two-key design was unified into one; noted here per the
   ruling). Docs carry the non-negotiable rule: use a DEDICATED key —
   never a personal nsec. SecretHygieneTest proves a known key appears
   in NO output path (file log, relay payloads, profile, feed) in hex
   or nsec form.
9. **NPCs command parity**: `/backupmarket [balance|info|buy|sell]`
   is the primary legacy surface; `/market` is an alias on the same
   handlers (price ≈ info). Prompts echo the door used.
10. **DivinityEconomy command parity** (verified against the 4.0.0
    jar's plugin.yml): buy, sell, sellall (with `!` exclusions),
    handbuy, handsell, value, information, handinformation, handvalue,
    balance (bal/cash/money), listbalances→/baltop, listitems→/search,
    sendcash, plus admin editbal/setbal/clearbal and
    setvalue(setprice)/setstock. Collision rule implemented as
    documented understudies — while Divinity is installed its
    registrations answer; Argutus never fights it. Divinity-only gaps
    named in README + SPEC: enchant market, economy mail, ehelp.
11. **XP market IN and enabled** (reverses the XP part of ruling 10's
    out-of-scope list; enchant + mail remain gaps): `/xpbuy`/`/xpsell`
    in experience points, reserved key `argutusmarket:xp` (never in
    item surfaces), config seed 0.05 then the shadow-learning curve,
    total refusals only, `xp-market.enabled` default TRUE.
12. **Federation book source**: `seed` (default; one-time
    signature-verified import, then divergence), `follow`, `own`;
    the notice ships as the config header comment, a first-run console
    log, and a permanent `/market status` line. Consuming sends
    nothing — no phone-home, stated in README + SPEC.
13. **Follow mode REPLACED** (one-way price tracking is gone): one
    shared demand pool — the mimic curve on combined volume, bounded
    to ±5% per window by default, per-reporter volume capped; trend
    reports as NIP-17 gift-wrapped DMs; influence flows both ways via
    the upstream's aggregate.
14. **Auto-join REPLACES the manual whitelist**: a well-formed,
    validly-signed join DM registers the sender in the hub's
    federation registry (the auto-accept config is gone). Operator
    control is the DENYLIST (config + `/market federation revoke`);
    revoked members' reports count for nothing and their joins are
    refused until un-revoked. Registry/denylist/scores persist.
15. **BehaviorMonitor**: five deterministic signals (self-consistency,
    curve consistency, volume plausibility incl. cap-probing,
    manipulation patterns, protocol hygiene incl. replay rejection),
    trust score with restore, de-weight below 70 (proportional),
    quarantine below 40 (reports ignored + operator alert),
    auto-revoke after 3 (default) consecutive quarantined windows;
    every step event-logged; operator overrides by command
    (weight/lift/reinstate/revoke). Tests: honest member holds full
    weight indefinitely; inflater walks the full ladder to the
    denylist; signal-2 fixture flags curve inconsistency only;
    replayed window rejected + flagged; quarantined reports provably
    move no price.

## Publish-time step (not done here, by design)

`market.upstream-npub` ships EMPTY with a marked comment: Tyler's real
main-market npub is filled in at publish/deploy time, when that market
identity exists. Until then, seed/follow with an empty npub simply
never connect (federation inactive, warning logged if unparseable).

## Honest limits

- The NIP-46 bunker path and NIP-17 DM path are implemented from the
  specs and verified against in-test fakes (fake bunker, fake relay);
  no live third-party bunker or relay has been driven by this build.
- Live prices/snapshots require the Divinity port's file access; a
  Vault-only adaptation exposes balances but no price table.
- Two-step confirm is a command-layer discipline (Bukkit) and is not
  unit-tested; all money cores beneath it are.
- Cross-instance discipline accepts one residual race: two instances
  settling the same player in the same instant read the same unsettled
  shard (the NPCs discipline has the same shape); the shard write is
  atomic and the window is one trade wide.
- Behavior counters (not scores) restart fresh on reboot — documented
  in SPEC §M11.
- Federation book-fetch for the behavior check reads members' PUBLIC
  feeds; a member that disables its feed simply can't be
  consistency-scored (its volume/plausibility/hygiene signals still
  apply).

## Staged artifacts

- `ArgutusMarket-0.1.0.jar` (vanilla, Paper 26.3)
- `ArgutusMarket-0.1.0-hybrid1.jar` (hybrid, Paper 1.21.1)
- `SHA256SUMS.txt`
