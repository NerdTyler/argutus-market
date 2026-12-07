# ArgutusMarket 0.3.1 — BUILD NOTES

**What this is:** the fix for the Companies/Factions outage of
2026-12-06. After DivinityEconomy was removed, ArgutusCompanies
and ArgutusFactions disabled themselves at enable on both
servers — "Vault economy provider not found - ArgutusCompanies
cannot run money systems. Disabling." — because they enable in
the same window in which ArgutusMarket used to register its
Vault economy (onEnable) and hard-fail when the ServicesManager
has no Economy registration at their enable time. SPEC §M18 is
the design record. Two parts, both in ArgutusMarket; no other
plugin changes.

**Verification (builder's own builds):** full suites green in
BOTH trees — **186/186** each (181 pre-existing + 5 new:
EarlyRegistrationTest 5). Vanilla tree: JDK 25 / paper-api
26.3.build.262-stable; hybrid tree: JDK 21 / paper-api
1.21.1-R0.1-SNAPSHOT. Sources byte-identical across trees
except the plugin.yml version line, as always. A clean rebuild
of the vanilla tree produced entry-for-entry identical jar
contents (every file compared equal); the archive bytes differ
only in zip entry timestamps, as with every prior version.
**Nothing in this staging was deployed, pushed, or run against
a live server.**

## The fix (§M18)

- **plugin.yml (both trees):** `loadbefore: [ArgutusCompanies,
  ArgutusFactions]` added (with an explanatory comment), so the
  market loads and enables ahead of the two dependents whose
  enable-time provider check hard-fails.
- **Registration moved to onLoad (standalone mode only).** The
  §M16 ProviderDecision (REGISTER / TAKEOVER at Highest only
  when `market.take-over-economy: true` / BLOCKED) is now made
  during `onLoad()`, and a REGISTER or TAKEOVER outcome
  registers the Vault economy in the same breath — before any
  plugin's onEnable runs. The shared store is constructed and
  loaded in onLoad (data-folder reads are legal there), the
  StandaloneEconomyPort wraps it, and the PromotedEconomy
  Vault face is built over it immediately.
- **Pre-enable calls are safe.** PromotedEconomy delegates to
  the loaded store and nothing else (its name-based variants
  resolve through Bukkit's offline-player lookup, which is
  live during load). Anything Companies/Factions — or Vault
  itself — asks between onLoad and onEnable is answered from
  the book; there is no half-initialized state to NPE on.
- **No double registration.** The new pure bookkeeping class
  `com.argutus.market.economy.EarlyRegistration` carries the
  load-time decision across the load → enable boundary.
  onEnable reuses that decision verbatim (re-deciding would
  see the market's own early registration and lose the
  take-over/blocked facts), and the startup promotion hook
  (`registerPromotedEconomy`) detects the landed registration
  and stands down with a log line instead of registering a
  second time. A handback unregisters and frees the
  bookkeeping, so a later promotion may register again.
- **Legacy-mirror mode is untouched.** onLoad registers
  nothing (the EarlyRegistration is inactive), Divinity
  remains the provider, and onEnable behaves exactly as in
  0.3.0 — including the fresh ProviderDecision path, which
  also remains as the standalone fallback for a host that
  somehow skipped onLoad.
- **Honest surfaces.** Boot logs say the provider registered
  "during onLoad (§M18)" when it did; the TAKEOVER warning
  fires once, at load; the BLOCKED warning fires at load and
  the operative severe + read-only refusal still lands at
  enable. `/market status`' economy-mode line appends
  "; provider registered during onLoad (§M18)" while the
  early registration stands.

## Tests

`EarlyRegistrationTest` (5, both trees):
- (a) standalone onLoad path registers before onEnable —
  REGISTER decision, `shouldRegisterAtLoad`, and the enable
  hook standing down after the mark;
- (b) mirror mode registers nothing in onLoad — inactive, no
  decision, and the promotion hook keeps its 0.3.0 job;
- (c) no double registration — the second `markRegistered()`
  is refused, and a handback frees the slot exactly once;
- plus BLOCKED never registering on either path, and TAKEOVER
  registering at load.

## Seams invented (flagged honestly)

1. **EarlyRegistration as the seam.** The plugin class cannot
   be unit-tested headlessly (Bukkit), so the load → enable
   bookkeeping lives in a pure class in the economy package,
   in the ProviderDecision pattern; ArgutusMarket.java only
   wires it. The tests pin the bookkeeping, not a live boot —
   the live proof (Companies/Factions enable lines) belongs
   to the deploy window, as with prior versions.
2. **The load-time decision's field of view.** At onLoad, the
   decision sees only providers registered by other plugins'
   onLoad (in this fleet, none but ours). A foreign economy
   registering later at enable at a higher priority could
   still displace this registration — the same exposure 0.3.0
   had at enable. Recorded in SPEC §M18, not hidden.
3. **Config read in onLoad.** The mode/store path are read
   via getConfig() during onLoad (file if present, jar
   defaults otherwise); saveDefaultConfig still runs at
   onEnable exactly as before. No config keys were added,
   removed, or renamed.

## Deploy shape (for the operator — NOT done here)

Drop-in jar replacement on both servers, same config, no
data migration. Expected boot proof: the market's
"registered as the Vault economy provider during onLoad
(§M18)" line, followed by ArgutusCompanies and
ArgutusFactions enabling WITHOUT the "Vault economy provider
not found" error, and NPCs logging its Companies/Factions
hooks connected. Rollback is the 0.3.0 jar.
