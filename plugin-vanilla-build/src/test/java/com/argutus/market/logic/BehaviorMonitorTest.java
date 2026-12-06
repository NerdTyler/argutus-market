package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behavior check (§M11) on deterministic fixtures: it
 * scores consistency, not intent. An honest member holds full
 * weight indefinitely; liars slide down the ladder on schedule.
 */
class BehaviorMonitorTest {
    private static final double EPS = 1e-9;
    private static final BehaviorMonitor.Config CFG = BehaviorMonitor.Config.defaults();

    private static BehaviorMonitor.WindowInput window(Map<String, double[]> volumes,
                                                      Map<String, BehaviorMonitor.BookSnap> prev,
                                                      Map<String, BehaviorMonitor.BookSnap> now,
                                                      Map<String, Double> combined,
                                                      long start) {
        return new BehaviorMonitor.WindowInput(volumes, prev, now, combined, Map.of(), 0, 1000, start, start + 60_000, start + 60_000);
    }

    private static Map<String, BehaviorMonitor.BookSnap> book(double price, double stock) {
        return Map.of("OAK_LOG", new BehaviorMonitor.BookSnap(price, stock, 0.5));
    }

    @Test
    void anHonestMemberHoldsFullWeightIndefinitely() {
        BehaviorMonitor monitor = new BehaviorMonitor();
        BehaviorMonitor.MemberState st = new BehaviorMonitor.MemberState();
        double price = 100, stock = 1000;
        long start = 0;
        for (int w = 0; w < 8; w++) {
            // Sells 100: the curve says the price becomes 100 × (1000/(1000+100))^0.5 — and the book says exactly that.
            double newPrice = PriceMath.mimicPrice(price, stock, stock + 100, 0.5);
            var out = monitor.evaluate(st, window(Map.of("OAK_LOG", new double[]{0, 100}),
                    book(price, stock), book(newPrice, stock + 100),
                    Map.of("OAK_LOG", 100.0), start), CFG);
            assertTrue(out.flags().isEmpty(), "honest window " + w + " flagged: " + out.flags());
            assertEquals(100, st.score, EPS);
            assertEquals(1.0, st.weight(CFG), EPS);
            price = newPrice;
            stock += 100;
            start += 60_000;
        }
    }

    @Test
    void curveInconsistencyFlagsSignal2NotSignal1() {
        BehaviorMonitor monitor = new BehaviorMonitor();
        BehaviorMonitor.MemberState st = new BehaviorMonitor.MemberState();
        long start = 0;
        BehaviorMonitor.Outcome out = null;
        for (int w = 0; w < 2; w++) {
            // Own volume is tiny (net +10 → predicted ≈ 99.5, book says 99.5: self-consistent).
            // The COMBINED pool moved +900 → the curve predicts ≈ 72.6 — the book never followed: signal 2.
            out = monitor.evaluate(st, window(Map.of("OAK_LOG", new double[]{0, 10}),
                    book(100, 1000), book(99.5, 1010),
                    Map.of("OAK_LOG", 900.0), start), CFG);
            start += 60_000;
        }
        assertTrue(out.flags().contains(BehaviorMonitor.Signal.CURVE_CONSISTENCY));
        assertFalse(out.flags().contains(BehaviorMonitor.Signal.SELF_CONSISTENCY));
    }

    @Test
    void aReplayedWindowIsRejectedAndFlagged() {
        BehaviorMonitor monitor = new BehaviorMonitor();
        BehaviorMonitor.MemberState st = new BehaviorMonitor.MemberState();
        var first = monitor.evaluate(st, window(Map.of("OAK_LOG", new double[]{0, 10}),
                book(100, 1000), book(99.5, 1010), Map.of("OAK_LOG", 10.0), 60_000), CFG);
        assertFalse(first.rejectReport());
        double scoreAfterFirst = st.score;
        var replay = monitor.evaluate(st, window(Map.of("OAK_LOG", new double[]{0, 10}),
                book(100, 1000), book(99.5, 1010), Map.of("OAK_LOG", 10.0), 60_000), CFG);
        assertTrue(replay.rejectReport());
        assertTrue(replay.flags().contains(BehaviorMonitor.Signal.PROTOCOL_HYGIENE));
        assertTrue(st.score < scoreAfterFirst); // the replay cost it
    }

    @Test
    void washVolumeFlagsManipulation() {
        BehaviorMonitor monitor = new BehaviorMonitor();
        BehaviorMonitor.MemberState st = new BehaviorMonitor.MemberState();
        long start = 0;
        BehaviorMonitor.Outcome out = null;
        for (int w = 0; w < 2; w++) {
            // Buys 500 AND sells 500 on the same item, same window — offsetting volume, net zero, book unmoved (consistent).
            out = monitor.evaluate(st, window(Map.of("OAK_LOG", new double[]{500, 500}),
                    book(100, 1000), book(100, 1000), Map.of("OAK_LOG", 0.0), start), CFG);
            start += 60_000;
        }
        assertTrue(out.flags().contains(BehaviorMonitor.Signal.MANIPULATION));
    }
}
