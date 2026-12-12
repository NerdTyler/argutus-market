# Market faction tax — checkpoint
Started: 2026-12-11 ~13:54 EST (Tyler order 13:52: "actor location tax does still apply, add a tax to the market for factions?")
Scope: ArgutusMarket 0.4.4. Item buy/sell taxed to claim-owning faction at actor location. No deploy/push by builder.
Completed: Gord audit; implementation both trees; SPEC §M24; vanilla suite 285/285 (274+11 new)
Remaining: hybrid suite, staged jars+hashes, commit
Phase: packaging vanilla, then hybrid suite+package
Next gate: builder completion -> Gord verification -> deploy decision
Updated: 2026-12-11 ~14:00 EST

## COMPLETION MARKER — 2026-12-11 ~14:05 EST
Units: 6/6 done (audit / math+hook / service judge+execute / doors+GUI+quotes / records+replay / SPEC+tests+staging)
Tests: vanilla 285/285, hybrid 285/285 (274 pre-existing + 11 new), 0 failures/errors/skipped
Jars: staged-044-market-tax/ArgutusMarket-0.4.4.jar + ArgutusMarket-0.4.4-hybrid1.jar, SHA256SUMS.txt verified against jar contents (plugin.yml 0.4.4/0.4.4-hybrid1, softdepend ArgutusFactions both)
Failures: none. One catch during staging: hybrid plugin.yml initially missed the softdepend line (rsync excludes plugin.yml) — fixed, repackaged, rehashed.
Named limits: sells/XP/enchant untaxed; OUTAGE backup-credit buys untaxed (anti-mint); placeholders pre-tax unit quote.
Next gate: Gord diff/rebuild/suite verification -> deploy decision. NOT deployed, NOT pushed.
