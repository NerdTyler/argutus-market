package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.event.nostr.Schnorr;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.logic.PriceMath;
import com.argutus.market.logic.BehaviorMonitor;
import com.argutus.market.logic.TrendMath;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Federation (§M11): the seed import (signed book in, divergence
 * after), the demand pool (combined-volume pricing, convergence,
 * the bounded pull), the automatic join (a signed join message
 * IS the approval — registry, not gate), the denylist, and the
 * behavior ladder end to end.
 */
class FederationTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;

    @TempDir File dir;

    private static String pub(int b) {
        byte[] k = new byte[32];
        k[31] = (byte) b;
        return MarketEvent.hex(Schnorr.pubkey(k));
    }

    private static byte[] key(int b) {
        byte[] k = new byte[32];
        k[31] = (byte) b;
        return k;
    }

    private static FederationService hub() {
        return new FederationService(FederationService.Mode.OWN, null, Set.of(), 1000, 60_000, T0,
                BehaviorMonitor.Config.defaults());
    }

    private static String report(long windowStart, String item, double buyVol, double sellVol) {
        return "{\"app\":\"argutus-market\",\"type\":\"trend-report\",\"window-start\":\"" + windowStart
                + "\",\"window-end\":\"" + (windowStart + 60_000)
                + "\",\"items\":\"" + item + "=" + buyVol + "," + sellVol + "\"}";
    }

    /** A fake relay carrying one market's published price book. */
    private static final class BookRelay implements NostrTransport {
        final List<String> stored = new java.util.ArrayList<>();
        @Override public boolean publish(String eventJson) { stored.add(eventJson); return true; }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) {
            return stored.stream().filter(j -> {
                var e = NostrEvents.parse(j);
                return e != null && e.kind() == kind && (authors == null || authors.contains(e.pubkey()));
            }).toList();
        }
    }

    private static String bookEvent(byte[] key, long day, String itemsJson) {
        String content = "{\"app\":\"argutus-market\",\"kind\":\"price-book\",\"day\":" + day
                + ",\"state\":\"MIRRORING\",\"items\":{" + itemsJson + "}}";
        return NostrEvents.sign(key, 1_700_000_000L, NostrEvents.KIND_APP_DATA,
                List.of(List.of("d", "price-book"), List.of("t", "argutus-market")), content).toJson();
    }

    @Test
    void seedImportsASignedBookAndThenDiverges() {
        BookRelay relay = new BookRelay();
        relay.publish(bookEvent(key(51), 100, "\"OAK_LOG\":{\"price\":2.0,\"stock\":500,\"buy\":2.0,\"sell\":2.0,\"elasticity\":0.0}"));
        var book = UpstreamBook.fetchBook(relay, pub(51));
        assertTrue(book.isPresent());
        assertEquals(100, book.get().day());
        assertEquals(2.0, book.get().entries().get("OAK_LOG").price(), EPS);

        SharedMarketStore store = new SharedMarketStore(dir);
        store.recordSnapshot(book.get().day(), book.get().entries(), 7);
        store.markBookSeeded();
        assertTrue(store.bookSeeded());
        store.shadowImport("OAK_LOG", 100);
        assertEquals(400, store.shadowQty("OAK_LOG"), EPS);
        // A WRONGLY-SIGNED book (different key than the configured upstream) is rejected.
        BookRelay forged = new BookRelay();
        forged.publish(bookEvent(key(52), 101, "\"OAK_LOG\":{\"price\":0.01,\"stock\":1,\"buy\":0,\"sell\":0,\"elasticity\":0.0}"));
        assertTrue(UpstreamBook.fetchBook(forged, pub(51)).isEmpty());
    }

    @Test
    void combinedVolumePricingConvergesAndEqualsSoloWhenRemoteIsZero() {
        double solo = com.argutus.market.logic.PriceMath.mimicPrice(100, 1000, 500, 0.5);
        double combinedQty = TrendMath.combinedQty(500, 500);
        double combined = com.argutus.market.logic.PriceMath.mimicPrice(100, 1000, combinedQty, 0.5);
        assertEquals(100.0, combined, EPS);
        assertTrue(combined < solo); // convergence toward the pool's price
        assertEquals(solo, com.argutus.market.logic.PriceMath.mimicPrice(100, 1000, TrendMath.combinedQty(500, 0), 0.5), EPS);
    }

    @Test
    void theInfluenceCapBindsAnAbsurdReport() {
        assertEquals(105.0, TrendMath.boundedPrice(100, 10_000, 0.05), EPS);
        assertEquals(95.0, TrendMath.boundedPrice(100, 0.01, 0.05), EPS);
    }

    @Test
    void aSignedJoinRegistersTheMemberAndItsReportsThenCount() {
        FederationService fed = hub();
        // An UNREGISTERED market's report counts for nothing — it has not joined.
        assertNull(fed.handleInbound(pub(61), report(0, "OAK_LOG", 0, 100), Map::of, T0));
        assertEquals(0.0, fed.netRemoteVolume("OAK_LOG"), EPS);
        // The join message IS the approval: well-formed + validly signed (the unwrap upstream of this seam verified the signature).
        assertEquals("joined", fed.handleInbound(pub(61),
                FederationService.buildJoinRequest("Member Market", "wss://relay.example"), Map::of, T0));
        assertEquals(1, fed.federationSize());
        assertTrue(fed.isRegistered(pub(61)));
        // Now its reports count.
        assertEquals("report", fed.handleInbound(pub(61), report(0, "OAK_LOG", 0, 100), Map::of, T0 + 1));
        assertEquals(100.0, fed.netRemoteVolume("OAK_LOG"), EPS);
    }

    @Test
    void malformedJoinsRegisterNothing() {
        FederationService fed = hub();
        assertNull(fed.handleInbound(pub(61), "not json at all", Map::of, T0));
        assertNull(fed.handleInbound(pub(61), "{\"app\":\"someone-else\",\"type\":\"join-request\"}", Map::of, T0));
        assertEquals(0, fed.federationSize());
    }

    @Test
    void aRevokedMembersReportsChangeNothingAndItsRejoinIsRefused() {
        FederationService fed = hub();
        fed.handleInbound(pub(61), FederationService.buildJoinRequest("Member", ""), Map::of, T0);
        fed.handleInbound(pub(61), report(0, "OAK_LOG", 0, 100), Map::of, T0 + 1);
        assertEquals(100.0, fed.netRemoteVolume("OAK_LOG"), EPS);
        fed.revoke(pub(61), "operator");
        assertEquals(0.0, fed.netRemoteVolume("OAK_LOG"), EPS); // its counted report is gone too
        assertNull(fed.handleInbound(pub(61), report(60_000, "OAK_LOG", 0, 100), Map::of, T0 + 2));
        assertEquals("join-refused", fed.handleInbound(pub(61),
                FederationService.buildJoinRequest("Member", ""), Map::of, T0 + 3));
        // Reinstatement is the operator's act — and it works.
        fed.reinstate(pub(61));
        assertEquals("joined", fed.handleInbound(pub(61),
                FederationService.buildJoinRequest("Member", ""), Map::of, T0 + 4));
    }

    @Test
    void thePerReporterCapBindsAJoinedMemberExactlyAsBefore() {
        FederationService fed = hub();
        fed.handleInbound(pub(61), FederationService.buildJoinRequest("Member", ""), Map::of, T0);
        fed.handleInbound(pub(61), report(0, "OAK_LOG", 0, 5000), Map::of, T0 + 1); // claims 5000 sold
        assertEquals(1000.0, fed.netRemoteVolume("OAK_LOG"), EPS); // counted: 1000, the cap
    }

    @Test
    void seedModeNeverTradesTrends() {
        FederationService fed = new FederationService(FederationService.Mode.SEED, pub(60), Set.of(), 1000, 60_000, T0,
                BehaviorMonitor.Config.defaults());
        fed.recordTrade("OAK_LOG", 100, true);
        assertFalse(fed.trendsActive());
        fed.handleInbound(pub(61), FederationService.buildJoinRequest("Member", ""), Map::of, T0);
        fed.handleInbound(pub(61), report(0, "OAK_LOG", 0, 10), Map::of, T0 + 1);
        assertEquals(0.0, fed.netRemoteVolume("OAK_LOG"), EPS); // a seeded book diverges freely — trends never steer it
    }

    @Test
    void theBehaviorLadderDeweightsQuarantinesAndRevokesAnInflater() {
        FederationService fed = hub();
        String member = pub(61);
        fed.handleInbound(member, FederationService.buildJoinRequest("Inflater", ""), Map::of, T0);
        // Its published book NEVER moves, while it reports enormous sells window after window.
        Map<String, BehaviorMonitor.BookSnap> frozenBook = Map.of("OAK_LOG", new BehaviorMonitor.BookSnap(100, 1000, 0.5));
        boolean sawDeweight = false, sawQuarantine = false;
        long start = 0;
        for (int w = 0; w < 10 && !fed.isDenied(member); w++) {
            String outcome = fed.handleInbound(member, report(start, "OAK_LOG", 0, 5000), () -> frozenBook, T0 + start + 1);
            if ("quarantined".equals(outcome)) sawQuarantine = true;
            var view = fed.membersView().get(0);
            if (view.weight() < 1.0 && view.weight() > 0) sawDeweight = true;
            if (view.quarantined()) {
                sawQuarantine = true;
                assertEquals(0.0, fed.netRemoteVolume("OAK_LOG"), EPS); // a quarantined member's reports move no price
            }
            start += 60_000;
        }
        assertTrue(sawDeweight, "the inflater was de-weighted on the way down");
        assertTrue(sawQuarantine, "the inflater was quarantined");
        assertTrue(fed.isDenied(member), "sustained quarantine auto-revoked it into the denylist");
        assertEquals(0.0, fed.netRemoteVolume("OAK_LOG"), EPS);
    }

    @Test
    void xpTradesAndTransfersFlowThroughTheService() {
        FakeEconomyPort port = new FakeEconomyPort();
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        SharedMarketStore store = new SharedMarketStore(new File(dir, "xp"));
        store.setReferenceBasis(Map.of(MarketService.XP_KEY, 0.05), 1.0);
        MarketService s = new MarketService(store, port, MarketService.Settings.defaults(),
                Logger.getLogger("test"), new MarketService.LifecycleHook() {
                    @Override public void onPromoted() {}
                    @Override public void onHandback() {}
                });
        s.onStartup(T0);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        port.balances.put(a, 100.0);
        var buy = s.executeXpBuy(a, "A", 100, 100, T0 + 1);
        assertTrue(buy.ok());
        // §M23 (0.4.3): buying all 100 seed points drains the XP book, so the buy
        // settles for the curve integral ∫₀¹⁰⁰ (= 10.0), not 100 × 0.05 flat.
        assertEquals(90.0, port.balance(a), EPS);
        var sell = s.executeXpSellMoney(a, "A", 50, 100, T0 + 2);
        assertTrue(sell.ok());
        var pay = s.transfer(a, "A", b, "B", 10, 100, T0 + 3);
        assertTrue(pay.ok());
        assertEquals(10.0, port.balance(b), EPS);
        assertFalse(s.transfer(a, "A", b, "B", 10_000, 100, T0 + 4).ok());
        assertEquals(10.0, port.balance(b), EPS); // untouched after the refused payment
    }
}
