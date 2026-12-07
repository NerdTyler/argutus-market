# DivinityEconomy 4.0.0 → ArgutusMarket 0.3.2 — Parity Audit

**Date:** 2026-12-06 (EST) · **Scope:** READ-ONLY audit. Nothing built, changed, or deployed.
**Divinity source of truth:** the actual 4.0.0 jar (`DivinityEconomy.jar`, retired copy from the
ThinkPad) — plugin.yml extracted, command classes read via `javap -c`, locale `en_GB.yml`,
plus the LIVE data folder from the ThinkPad (`config.yml`, `entities.yml`, `potions.yml`,
`experience.yml`, `mail.yml`).
**Argutus source of truth:** `~/workspace/argutus-market` @ 7603b9a (branch `gord/market-032`,
0.3.2) — plugin.yml, `DivinityParityCommands`, `MarketCommands`, `MailCommands`, `MarketHub`,
`logic/AmountWords`, `logic/ItemKeys`, shipped `config.yml`, and SPEC §M1–§M19.
The hybrid tree is source-identical to the vanilla tree except plugin.yml version lines
(verified by recursive diff), so every finding applies to both servers.

**Headline:** SPEC §M13 claims "a Divinity-shaped command line parses identically." Against the
jar, that claim does not hold. The core trade verbs are covered, but Divinity's grammar is
*forgiving* in ways the port is not: every Divinity trade command defaults a missing amount to 1,
Divinity resolves ~26,000 shorthand item names, its sellall speaks commas, its search speaks a
wider order vocabulary, and whole Divinity surfaces (help, notification mail, placeholders,
potion/entity token markets, admin doors) have no Argutus equivalent. §M13's closing claim —
"none among economy surfaces" unported besides `ehelp` — is not accurate against the jar.

## Classification table

| Class | Count | Meaning |
|---|---|---|
| COVERED | 24 command forms | Divinity surface exists in Argutus with the same player-visible behaviour |
| GAP | 23 items | A player (or admin) doing the Divinity thing is refused, silently mis-served, or the surface does not exist |
| COSMETIC | 7 items | Wording/format/permission-shape differences only |
| INTENTIONALLY-DIFFERENT | 5 items | Tyler's rulings in SPEC §M1–§M19 supersede Divinity (listed so they are not re-reported as gaps) |
| SUPERSET (Argutus-only) | 6 items | Argutus surfaces with no Divinity counterpart — not gaps, recorded for completeness |

GAP-2 (buy-side amount words) is counted as a GAP because a player typing it today is refused;
it is simultaneously the §M19 deferred ruling — the fix awaits Tyler's buy-max semantics call.

---

## GAPs

### GAP-1 — Quantity-less trade forms (the whole cluster)
Divinity initialises the amount to **1** in every trade command and accepts the command with the
amount omitted. Bytecode evidence (arg-count switches in each `onPlayerCommand`):
`commands/market/Buy.class` (1 arg → amount stays 1), `Sell.class` (same),
`HandBuy.class` (0 args → 1), `HandSell.class` (0 args → 1),
`commands/experience/ExperienceBuy.class` / `ExperienceSell.class` (0 args → 1).
Argutus refuses all of these with usage text (`DivinityParityCommands`: buy/sell require
`args.length >= 2`; hand doors require `args.length >= 1`; xp doors require an amount).
Player actions that fail: `/sell dirt`, `/buy dirt`, `/handsell`, `/handbuy`, `/xpsell`, `/xpbuy`.

### GAP-2 — Buy-side amount words (deferred by §M19, still a live refusal)
- `/buy <item> max` — Divinity `Buy.class`: arg2 == `W_max` → amount =
  `MarketableMaterial.getAvailableSpace(player)` (fill the free inventory space for that
  material, then normal stock/balance judging). Argutus: "Amount must be a positive number."
- `/xpbuy max` — Divinity `ExperienceBuy.class`: `W_max` → `ExpManager.getMaxTradableExp()`.
  Argutus: numeric only.
§M19 deliberately leaves the buy side numeric-only pending Tyler's ruling on what buy-max means
(balance-capped vs stock-capped). Recorded here because it is the same keystroke family as the
`/sell … max` incident that triggered this audit.

### GAP-3 — `/handvalue` bare and `/handvalue max`
Divinity `HandValue.class`: amount defaults 1; **0 args** sets a flag resolved to the held
stack's `getAmount()`; arg `max` (W_max) does the same. So bare `/handvalue` and
`/handvalue max` both value the whole held stack. Argutus `handvalue` requires an amount
argument and parses it with `Integer.parseInt` — both forms are refused.

### GAP-4 — `/value <item>` with no amount
Divinity `Value.class`: 1 arg → amount defaults 1. Argutus requires 2 args (usage error).

### GAP-5 — `/esell` quantity-less form, and `/esell max`
Divinity `EnchantHandSell.class` arg switch: **1 arg** = the enchant name with amount defaulting
to 1 level — *unless* the single argument is `max` (W_max check on arg 0), which takes the
whole-item path and sells **all enchants on the held item**. Argutus requires
`/esell <enchant> <levels>`: `/esell sharpness` → usage error; `/esell max` → "Unknown enchant:
max". (Inversion worth noting: Argutus 0.3.2 accepts `/esell sharpness max`, which Divinity's
2-arg path — a bare `Converter.getInt` — actually refuses. Argutus is ahead there, behind here.)

### GAP-6 — `/esellall` scope: whole inventory vs held item
Divinity's plugin.yml description says "in the user's inventory", and the bytecode agrees:
`EnchantSellAll.class` calls `PlayerManager.getInventoryMaterials(player)` — every enchanted
item in the inventory is stripped and sold. Argutus `esellall` strips only the held item
(`EnchantItems.allOf(hand)`). SPEC §M13/§M15 describe the held-item behaviour as the port's
design, but §M13's stated basis is parity with the jar — against the jar this is a divergence,
not a faithful port. A player running `/esellall` to clear a bag of enchanted loot sells one
item's enchants and keeps the rest, with no message saying so.

### GAP-7 — `/sellall` comma form (one direction is dangerous)
Divinity `SellAll.class`: accepts **at most one argument**, split on commas
(`String.split(",")`); a leading `!` makes the whole list an exclusion list. That is the form
Divinity's own usage string documents: `/sellall!<items,to,not,sell>`, `/sellall <items,to,sell>`.
Argutus parses space-separated arguments, one key per arg, `!` per item.
- `/sellall dirt,stone` in Argutus → one include-key `dirt,stone` that matches nothing →
  "Nothing tradeable to sell."
- `/sellall !dirt,stone` in Argutus → one exclude-key `dirt,stone` that matches nothing →
  **everything tradeable sells, dirt and stone included** — the exact items the player tried to
  protect. Two-step confirm shows a manifest, which is the only thing standing between the
  player and the mistake.

### GAP-8 — `/search` order vocabulary and direction
Divinity `ItemList.class`: the order argument is matched case-insensitively against alias lists
— alphabetical: `ALPHABETICAL`, `ALPHA`, `A`; price: `PRICE`, `P`, `VALUE`, `V`; stock: `STOCK`,
`S`, `AMOUNT` (static alias lists in the class) — and a leading `+`/`-` on the order word sets
ascending/descending; an unrecognised order is a usage **error**. Argutus accepts only the
literal words `name` / `price` / `stock`, sorts price **descending**, and silently falls back
to name order for anything else. So `/search dirt p` and `/search dirt -price` return silently
different orderings than Divinity, with no error to warn the player. (Page size matches: 10
per page both sides; bare `/search` listing everything matches.)

### GAP-9 — Missing command aliases
Divinity plugin.yml registers aliases Argutus never does. A player typing any of these gets
"unknown command" (or, worse, another plugin's command of the same name):
`pay`, `transfer` (sendcash) · `hb` (handbuy), `hs` (handsell) · `val` (value) ·
`materialinfo`, `minfo`, `iteminfo` (information) · `handinfo` (handinformation) · `hv`
(handvalue) · `es` (esell), `eb` (ebuy), `ev` (evalue), `ei` (einfo), `ehv` (ehandvalue) ·
`xps`, `expsell`, `leveldown` (xpsell), `xpb`, `expbuy`, `levelup` (xpbuy) · `bt`, `listbal`
(listbalances — Argutus keeps only `baltop`) · `itemlist`, `itemslist`, `items`, `find`
(listitems — Argutus keeps only `search`) · `adjustbal` (editbal), `setcash`, `setbalance`
(setbal), `clearcash` (clearbal) · `de` (ehelp's alias; moot while ehelp itself is missing).

### GAP-10 — Admin enchant doors: `/esetvalue`, `/esetstock`
Divinity registers `eSetValue` (alias `esetprice`) and `eSetStock` (alias `esetquantity`) for
pricing/stocking enchants by name. Argutus has no such commands. Partial mitigation, unverified
end-to-end: `/setvalue enchant:sharpness 5` passes `ItemKeys.keyOf`'s colon passthrough and
lands on the enchant book line — but the Divinity-shaped command an admin would actually type
does not exist.

### GAP-11 — `/banitem` and `/banenchant`
Divinity admin commands toggle an item/enchant's tradability (`<name> <true|false>`).
`MarketService` contains no ban/ALLOWED toggle at all; the nearest Argutus act is editing the
book, which is not an operator command. No equivalent surface.

### GAP-12 — Admin `/reload` and `/save` (typed)
Divinity: `/reload materials|enchants|potions|entities|experience|config` and the matching
`/save` set (tab-completed from the ReloadTC/SaveTC vocabularies). Argutus has no equivalent;
`/market rebuild` (event-log replay) and `/market import` are different acts, not data reloads.

### GAP-13 — Balance-admin self forms and console use
Divinity `EditBal.class` (SetBal/ClearBal identical in shape): the **player** form accepts one
argument — `/editbal <amount>` targets the sender (`onPlayerCommand` case 1: target = sender) —
and all three commands implement `onConsoleCommand`, so console/rcon can run them with a target.
Argutus `admin()` always takes the target as arg 0 (`/editbal 100` → "No such player: 100";
bare `/clearbal` → usage) and refuses non-player senders outright ("Balance admin is player-run
(two-step confirm)").

### GAP-14 — `/readmail` + `/clearmail`: the economy-notification inbox
Divinity's mail is the economy's own notification stream: offline players accumulate economy
notices (mail.yml in its data folder; locale MAIL_* entries), read with `/readmail [page]`
(alias `mailread`) and cleared with `/clearmail all|unread|read` (aliases `mailclear`).
Argutus generates no such stream and has no such commands. Argutus `/mail` (§M17) is a
player-to-player mail system with attachments — a different feature that happens to share the
word; a player looking for "what happened to my money while I was offline" has nowhere to look.

### GAP-15 — `/economynotifications` toggle
Divinity lets a player toggle their own economy notifications (`/economynotifications
[true|false]`, and admins can set another player's). Argutus has no per-player toggle — the
nearest knob is the server-wide config `mail.notify-linked` (npub DM notifications), which the
player cannot touch.

### GAP-16 — `/ping`
Divinity registers `/ping` (permission de.misc.ping) answering "Pong!" (locale
PING_PingResponse). Argutus registers nothing. Trivial, but it is a command a player can type.

### GAP-17 — `/ehelp` (known going in — verified still absent)
Divinity's help browser: `/ehelp <command name>`, `/ehelp <page number>`,
`/ehelp <search term> <page number>`, alias `de`, backed by per-command Help entries for the
whole command set. Argutus has no help surface for the parity commands (usage lines on error
are the only guidance). SPEC §M13 acknowledges this one; it remains the only *acknowledged*
unported surface, which the rest of this audit shows is not the whole story.

### GAP-18 — PlaceholderAPI `%de_*%` placeholders
Divinity soft-depends on PlaceholderAPI and registers an expansion of ~30 placeholders
(documented in its config header: `%de_player_balance%`, `%de_material_SValue_<name>%`,
`%de_material_stock_<name>%`, `%de_hand_value_total%`, `%de_exp_SValue_<amount>%`,
`%de_market_enabled%`, …). Argutus registers no PlaceholderAPI expansion (grep of the source
tree: no PlaceholderAPI reference). PlaceholderAPI **is installed on both servers**, so any
scoreboard, hologram, tablist, or NPC text referencing `%de_…%` renders the raw placeholder
string under Argutus.

### GAP-19 — Potion-variant token market
Divinity prices potion **variants** as distinct tokens (keyed MATERIAL_ID + POTION_TYPE —
e.g. `AWKWARD_LINGERING_POTION`). The LIVE data folder's `potions.yml` has **181 entries with
`ALLOWED: true`** — this market was genuinely trading. Argutus keys everything by Bukkit
Material (`ItemKeys`), so every potion variant collapses into the base `POTION` /
`LINGERING_POTION` / `SPLASH_POTION` line: variants cannot be priced, stocked, or sold as
themselves, and selling a rare variant pays the base-material price.

### GAP-20 — Entity spawner tokens
Same pattern, smaller: Divinity's entities market prices `<ENTITY>_SPAWNER` tokens. The live
`entities.yml` has exactly 2 ALLOWED: `BOGGED_SPAWNER` and `BREEZE_SPAWNER`. Argutus trades any
spawner as the plain `SPAWNER` material — the two priced tokens have no book lines.

### GAP-21 — Shorthand item-name grammar (~26,000 aliases)
Divinity ships `materialAliases.yml` with **25,959 alias entries**: concatenated forms
(`diamondsword` → DIAMOND_SWORD, `zombieegg` → ZOMBIE_SPAWN_EGG, `goldenapple`,
`ironsword`, `oaklog`), nicknames (`totem` → TOTEM_OF_UNDYING, `debris` → ANCIENT_DEBRIS,
`13cd` → MUSIC_DISC_13), plus an `enchantAliases.yml` (78 lines). Item arguments resolve
through this table in every Divinity command, and its tab-completers suggest from it.
Argutus `ItemKeys.keyOf` accepts only canonical material names and registry keys: `/buy totem`,
`/sell debris`, `/buy diamondsword` all fail ("Unknown item" / no book price) — names a
Divinity-trained player reaches for first.

### GAP-22 — Damaged / named / enchanted item sell handling
The live Divinity config turns on **Item Damage Scaling: true** in the Materials, Entities, and
Potions sections (damaged gear sells pro-rata to remaining durability — the config's own
comment: "if a sword has 10% durability, then the price of the sword will be 10%") and
**Ignore Named Items: true**; the locale carries refusal lines `MARKET_ItemIsEnchanted`
("%s is enchanted.") and `MARKET_ItemIsNamedOrLored` ("%s is named or lored."), referenced by
Divinity's material managers. Argutus counts and consumes stacks purely by Material
(`MarketCommands.consume`, parity `heldOf`): durability, names, lore, and enchantments are all
ignored — a damaged sword sells at full price, and an **enchanted** tool sold as material is
consumed at the plain material price with its enchantments destroyed (the enchant desk never
sees them). Argutus is the more permissive side here, but the behaviour difference is real
money in both directions.

### GAP-23 — `/backupmarket sell` amount words (known seam — verified in code)
`MarketCommands.sell` parses quantity through a private `parseQty` = bare
`Integer.parseInt`; `/backupmarket sell dirt max` → "Quantity must be a positive number." —
the exact refusal from the original `/sell COBBLESTONE max` incident, still live on the legacy
door after 0.3.2 fixed the parity doors. §M19 names this seam honestly; it is recorded here
because the audit's job is current state, and because `/backupmarket` is the primary legacy
surface (§M13's own table).

---

## COVERED (Divinity surface → Argutus equivalent)

| Divinity | Argutus | Where |
|---|---|---|
| `/buy <item> <qty>` numeric | identical shape, two-step confirm | `DivinityParityCommands.buy` |
| `/sell <item> <qty>` numeric | identical | `DivinityParityCommands.sell` |
| `/sell <item> max` | 0.3.2 §M19 `AmountWords` vs held count | `logic/AmountWords`, parity sell |
| `/sellall` bare (sell all tradeable) | identical | parity `sellall` |
| `/sellall <items…>` space form | accepted (superset of Divinity's comma form — see GAP-7) | parity `sellall` |
| `/handbuy <amount>` | identical | parity `hand` |
| `/handsell <amount>`, `/handsell max` | identical (§M19 words) | parity `hand` |
| `/information`, `/handinformation` | book quote (stock, buy, sell) | parity `information` |
| `/balance` + `bal`/`cash`/`money`, `/balance <player>` | identical names | parity `balance` |
| `/baltop` (`listbalances`) | 10/page, live-computed | parity `baltop` |
| `/search` bare + term + `name` order | contains-match, 10/page | parity `search` |
| `/sendcash <player> <amount>` | online + offline (played-before) targets | parity `sendcash` |
| `/xpbuy` / `/xpsell` numeric | **points** — matches Divinity's code (`ExpManager.getPlayerExp` sums total XP points; only its plugin.yml wording says "levels") | parity `xp`, §M12 |
| `/xpsell max` | total XP points (§M19) | parity `xp` |
| `/ebuy <enchant> <levels>` numeric | judged against current + max level | parity `ebuy` |
| `/esell <enchant> <levels>` numeric | identical | parity `esell` |
| `/evalue`, `/einfo`, `/ehandvalue` | present, sell-price based | parity enchant desk |
| `/setvalue` (alias `setprice`), `/setstock` on material keys | identical, console-capable | parity `admin` |
| `/editbal` / `/setbal` / `/clearbal <player> <amount>` | present in ledger/promoted modes, two-step | parity `admin` |
| XP market exists + enabled | §M12 ruling, seed 0.05 | config `xp-market.*` |
| Enchant market (buy/sell/value/info) | §M15 desk | parity enchant commands |
| Balance persistence / baltop source | store-backed in standalone mode | `SharedMarketStore` |
| `/backupmarket` legacy surface | primary legacy door (§M13) | `MarketCommands` |
| Tab completion exists | item keys, enchant names, player names, search orders | parity + market + mail `onTabComplete` |

## COSMETIC

- **C-1 baltop dressing:** Divinity appends a Server Total line, the reader's own position,
  and a last-ordered timestamp, served from a 60-second cached refresh. Argutus shows a bare
  paged list, computed live. Same data, less context.
- **C-2 `/value` display:** Divinity prints both a buy-value and a sell-value line for the
  amount (`VALUE_BuyResponse` / `VALUE_SellResponse`). Argutus prints the sell unit price only;
  both quotes are available via `/information`.
- **C-3 Money dressing:** Divinity formats with a `$` prefix, names the currency
  "Divinity"/"Divinity's", and prefixes chat with `&b[D.E]&9>`. Argutus prints bare rounded
  numbers under its own configurable currency names and colour scheme.
- **C-4 Permission shape:** Divinity has a per-command `de.*` tree, including
  `de.money.balanceOther` gating other players' balances. Argutus has two permissions
  (`argutusmarket.use`, `argutusmarket.admin`); `/balance <anyone>` is open to every user.
- **C-5 Locales:** Divinity ships 21 language files; Argutus messages are English-only.
- **C-6 Tab-completion amount vocabulary:** Divinity's tab-completers suggest `max` at sell /
  esell / XP amount positions (`EnchantHandSellTC` references `W_max`). Argutus completes
  nothing at any amount position — the word that started this audit is not discoverable
  in-game on the Argutus side.
- **C-7 Minimum send amount:** Divinity's live config floors `/sendcash` at 0.01. Argutus
  accepts any positive amount. (Also: Argutus's sell-side `all` keyword is a *superset* —
  Divinity's sell bytecode checks only `W_max`; `W_all` belongs to ClearMail. Harmless, but
  the §M19 text "Divinity accepted max (and all)" is half wrong against the jar.)

## INTENTIONALLY-DIFFERENT (SPEC rulings — not gaps)

- **I-1 Two-step confirm** on every trade, sendcash, and balance-admin act (§M13 table) —
  Divinity executes on first run. House law; the confirm echo is also what makes keyword
  amounts safe (re-judged on re-run).
- **I-2 The state machine** (§M7): mirror / outage-ledger / promoted modes and the
  `market.trading-enabled` gate mean the parity doors can refuse with gate text in states
  Divinity never had. By design.
- **I-3 Pricing model:** Argutus's dynamic book (elasticity 0.5, daily re-anchor, §M3/§M11)
  replaces Divinity's Pricing Model V2 scaling (buy 1.0 / sell 0.95, XP 1.25 / 1.2). Tyler-ruled.
- **I-4 Per-command toggles and per-world gates:** Divinity's config can disable each command
  and restrict markets/economy per world. Argutus has neither. Recorded as intentional only
  because the LIVE Divinity config had every toggle on and all worlds enabled — no live
  restriction was lost in the swap. If Tyler ever wants a world fenced off, this becomes a gap.
- **I-5 Buy-side `max` semantics deferred** (§M19) — dual-listed as GAP-2 because the refusal
  is live today; the *decision* to defer is the ruling, not an oversight.

## SUPERSET — Argutus surfaces with no Divinity counterpart

- The **GUI hub** (`/backupmarket` bare, `/market gui`): paged board, quantity ladders,
  sell-hand / sell-all tiles, XP and enchant views. Divinity has no GUI at all.
- **Player-to-player mail** with item/money attachments (`/mail …`, §M17) and npub linking
  (`/market linknpub`) with Nostr DM notifications.
- `/market status`, `/market federation …`, `/market rebuild`, `/market import divinity`,
  `/market handback`, `/backupmarket sell hand` (sell the whole held stack in one word).
- Sell-side `all` keyword (see C-7) and multi-argument mixed include/exclude `/sellall`.

## Method notes & evidence index

- Divinity behaviour was read from bytecode (`javap -c -p`) for: Buy, Sell, HandBuy, HandSell,
  HandValue, Value, SellAll, ItemList, EnchantHandSell, EnchantSellAll, ExperienceBuy,
  ExperienceSell, EditBal, plus a `W_max`/`W_all` reference census across every command class
  (W_max appears in exactly: Buy, Sell, HandSell, HandValue, EnchantHandSell, ExperienceBuy,
  ExperienceSell; W_all only in ClearMail). Dumps kept in `audit-divinity/javap/`.
- Live-data claims (GAP-19/20, GAP-22, C-7) rest on the ThinkPad's live Divinity data folder,
  copied to `audit-divinity/` (`divinity-config.yml`, `live-entities.yml`, `live-potions.yml`,
  `live-experience.yml`, `live-mail.yml`), not on the jar's shipped defaults — the shipped
  defaults mark most potion/entity tokens ALLOWED: false, the live files do not.
- Known going in, verified, not counted as discoveries: `/sell … max` fixed in 0.3.2 §M19
  (parity doors only — GAP-23 is the same words on the legacy door); `/ehelp` never ported
  (GAP-17, acknowledged in §M13).
