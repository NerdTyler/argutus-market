# Argutus Market

The modular market layer for the Argutus servers — built to be lifted onto
other servers, not welded into this one.

## What lives here (planned home)

- The price book: the §50 shadow quotes and the §51 price-backup snapshot.
- The backup market: the ledger market that trades while DivinityEconomy is
  down — and trades modded items (any non-minecraft: registry key) at all
  times, priced by reference table or a conservative scrap default until the
  shadow book learns real prices from trade volume.
- One internal trade interface (quote, buy, sell, balance) that the plugin
  commands and other Argutus plugins call, so another economy or market
  can be adapted behind it. The market is in-game only: chat trading
  (Discord / Armada) was removed from scope by order of Tyler, 2026-12-06.

## Status (2026-12-06)

ArgutusMarket 0.1.0 in build (2026-12-06), staged for verification before
anything ships. Today the backup market lives inside
ArgutusNPCs and the stock market inside ArgutusCompanies. This repo is the
standalone home they extract into as ordered work; nothing moves until an
extraction is planned, verified, and shipped the house way.

## Modularity rules

- No server-specific values in code: channels, identities, ceilings and
  prices are config; the Argutus deployment ships as an example config.
- Item handling is namespace-agnostic: any mod added later works the day it
  is installed, with no code change.
- Secrets never live in the repo.
