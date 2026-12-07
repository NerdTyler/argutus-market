package com.argutus.market.service;

import com.argutus.market.economy.StandaloneEconomyPort;
import com.argutus.market.event.FileEventLog;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.LocalSigner;
import com.argutus.market.event.nostr.Nip17;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrSigner;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.mail.MailCourier;
import com.argutus.market.mail.MailPiece;
import com.argutus.market.mail.MailStore;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-server mail (§M17, 0.3.0) incl. the compensation
 * fund (Tyler's ruling 2026-12-06): money and settlements
 * land EXACTLY ONCE — locally, under replayed claim events,
 * and across instances — the fund is the sender's escrowed
 * coin (never minted), pays no more than it holds, and its
 * unspent remainder goes home on completion or expiry. Mail
 * content exists on the relays only inside NIP-17 wraps.
 */
class MailServiceTest {
    private static final long T0 = 1_700_000_000_000L;
    private static final UUID SENDER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID RECIP = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID THIRD = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String BODY = "meet me at the old dock, bring the maps";

    @TempDir File root;

    /** The fake relay (same shape as the sync test's): stored JSON, p-tag gift-wrap fetches. */
    static final class FakeRelay implements NostrTransport {
        final List<String> stored = new ArrayList<>();
        @Override public boolean publish(String eventJson) { stored.add(eventJson); return true; }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) {
            List<String> out = new ArrayList<>();
            for (String json : stored) {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != kind) continue;
                if (authors != null && !authors.isEmpty() && !authors.contains(e.pubkey())) continue;
                out.add(json);
            }
            return out;
        }
        @Override public List<String> fetchGiftWraps(String recipientPubkeyHex, int limit) {
            List<String> out = new ArrayList<>();
            for (String json : stored) {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != 1059) continue;
                boolean addressed = e.tags().stream().anyMatch(t -> t.size() >= 2 && t.get(0).equals("p") && t.get(1).equals(recipientPubkeyHex));
                if (addressed) out.add(json);
            }
            return out;
        }
    }

    private static LocalSigner signerWith(int lastByte) {
        byte[] key = new byte[32];
        key[31] = (byte) lastByte;
        return new LocalSigner(key, NostrSigner.Mode.OWN_KEY);
    }

    private record World(SharedMarketStore store, MarketService market, MailService mail, FileEventLog log) {}

    /** One standalone market instance ("one server"): its own store, mail desk, and event log; the relay + fleet signer are shared when given. */
    private World world(String name, NostrSigner fleet, NostrTransport relay, MailService.Config config) {
        File dir = new File(root, name);
        SharedMarketStore store = new SharedMarketStore(new File(dir, "store"));
        store.recordSnapshot(100, Map.of("DIAMOND", new SharedMarketStore.PricePoint(42.5, 100, 0.5)), 7);
        FileEventLog log = new FileEventLog(new File(dir, "events"), name, Logger.getLogger("mail"));
        MarketService market = new MarketService(store, new StandaloneEconomyPort(store),
                MarketService.Settings.defaults(), Logger.getLogger("mail"),
                new MarketService.LifecycleHook() {
                    @Override public void onPromoted() {}
                    @Override public void onHandback() {}
                }, log);
        market.setStandaloneMode(true);
        market.onStartup(T0);
        MailCourier courier = fleet == null ? null : new MailCourier(fleet, relay, Logger.getLogger("mail"));
        MailService mail = new MailService(new MailStore(new File(dir, "mail")), market, courier, config, Logger.getLogger("mail"));
        mail.observeName(RECIP, "Recipient", T0);
        mail.observeName(SENDER, "Sender", T0);
        store.setLiveBalance(SENDER, 1000.0);
        return new World(store, market, mail, log);
    }

    private World localWorld(String name) {
        return world(name, null, null, MailService.Config.defaults());
    }

    private static MailPiece.Attachment plainLogs() {
        return new MailPiece.Attachment("OAK_LOG", 64, Map.of(), null, List.of(), 0, false,
                Map.of(), null, null, "OAK_LOG ×64");
    }

    private static MailPiece.Attachment foreignSword() {
        return new MailPiece.Attachment("DIAMOND_SWORD", 1,
                Map.of("enchant:sharpness", 5, "enchant:somemod:rage", 2),
                "Dragonslayer", List.of("Forged in argument"), 0.25, false,
                Map.of("somemod:glow", "1"), "paper:other-version", "BASE64BYTES", "Dragonslayer ×1");
    }

    private MarketEvent lastEvent(World w, String type) {
        MarketEvent found = null;
        for (MarketEvent e : w.log().replay()) if (e.type().equals(type)) found = e;
        return found;
    }

    // ------------------------------------------------------------ send / claim money, exactly once

    @Test
    void sendEscrowsAndClaimPaysExactlyOnceAcrossInstances() {
        FakeRelay relay = new FakeRelay();
        LocalSigner fleet = signerWith(7);
        World a = world("a", fleet, relay, MailService.Config.defaults());
        World b = world("b", fleet, relay, MailService.Config.defaults());

        var sent = a.mail().send(SENDER, "Sender", "Recipient", BODY, 100, 0, List.of(), 100, T0 + 1);
        assertTrue(sent.ok(), String.valueOf(sent.refusal()));
        assertEquals(900.0, a.store().liveBalance(SENDER), 1e-9, "the money escrows out of the sender at send");

        // The relays hold ONLY sealed wraps: neither the body nor the players' UUIDs appear anywhere in plaintext.
        for (String json : relay.stored) {
            assertFalse(json.contains(BODY), "mail body must never appear on a relay in plaintext");
            assertFalse(json.contains(RECIP.toString()), "recipient UUID must never appear on a relay in plaintext");
        }

        assertEquals(1, b.mail().courierTick(T0 + 2), "the sister instance files the mail from the wrap");
        assertEquals(1, b.mail().inbox(RECIP).size());
        var claim = b.mail().claimMoney(RECIP, sent.piece().id(), T0 + 3);
        assertTrue(claim.ok(), String.valueOf(claim.refusal()));
        assertEquals(100.0, b.store().liveBalance(RECIP), 1e-9);
        assertFalse(b.mail().claimMoney(RECIP, sent.piece().id(), T0 + 4).ok(), "a second claim refuses");
        assertEquals(100.0, b.store().liveBalance(RECIP), 1e-9, "and pays nothing twice");

        // The claim event syncs back to A: marking only — A's books never pay it again.
        MarketEvent claimEvent = lastEvent(b, MarketEvent.MAIL_CLAIM);
        assertNotNull(claimEvent);
        a.mail().applyRemoteEvent(claimEvent);
        assertFalse(a.mail().claimMoney(RECIP, sent.piece().id(), T0 + 5).ok());
        assertEquals(0.0, a.store().liveBalance(RECIP), 1e-9);
    }

    @Test
    void wrongPlayerCannotClaim() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", BODY, 25, 0, List.of(), 100, T0 + 1);
        assertTrue(sent.ok(), String.valueOf(sent.refusal()));
        var claim = a.mail().claimMoney(THIRD, sent.piece().id(), T0 + 2);
        assertFalse(claim.ok());
        assertEquals(0.0, a.store().liveBalance(THIRD), 1e-9);
        assertEquals(975.0, a.store().liveBalance(SENDER), 1e-9, "the escrow stands untouched");
    }

    @Test
    void componentBearingAttachmentRaisesTheSendWarningFlag() {
        World a = localWorld("a");
        var withSword = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 0, List.of(foreignSword()), 100, T0 + 1);
        assertTrue(withSword.ok(), String.valueOf(withSword.refusal()));
        assertTrue(withSword.componentWarning(), "a component-bearing attachment warns at send time");
        var plain = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 0, List.of(plainLogs()), 100, T0 + 2);
        assertTrue(plain.ok());
        assertFalse(plain.componentWarning());
    }

    // ------------------------------------------------------------ expiry: refund + fund home + items return

    @Test
    void expiryRefundsMoneyAndFundAndReturnsItemsExactlyOnce() {
        MailService.Config shortExpiry = new MailService.Config(1000, true, 9, 1000, 60_000, 600_000);
        World a = world("a", null, null, shortExpiry);
        var sent = a.mail().send(SENDER, "Sender", "Recipient", BODY, 50, 80, List.of(plainLogs()), 100, T0 + 1);
        assertTrue(sent.ok(), String.valueOf(sent.refusal()));
        assertEquals(870.0, a.store().liveBalance(SENDER), 1e-9, "money + fund escrow at send (50 + 80)");

        assertEquals(1, a.mail().expiryPass(T0 + 2000));
        assertEquals(1000.0, a.store().liveBalance(SENDER), 1e-9, "unclaimed money AND the unspent fund go home on expiry");
        // The items came back as a return mail addressed to the sender.
        var back = a.mail().inbox(SENDER);
        assertEquals(1, back.size());
        assertEquals(1, back.get(0).attachments().size());
        assertEquals("OAK_LOG", back.get(0).attachments().get(0).key());
        // A replayed pass settles nothing twice. (Checked before the RETURN mail's own
        // expiry at T0+3000 — a return mail expiring later is its own, separate settlement.)
        assertEquals(0, a.mail().expiryPass(T0 + 2500));
        assertEquals(1000.0, a.store().liveBalance(SENDER), 1e-9);
        // And a MAIL_EXPIRED applied on a sister instance marks without paying.
        World b = localWorld("b");
        double bSenderBefore = b.store().liveBalance(SENDER);
        b.mail().fileIncoming(com.argutus.market.mail.MailCodec.decode(
                com.argutus.market.mail.MailCodec.encode(sent.piece())), T0 + 1500);
        MarketEvent expired = lastEvent(a, MarketEvent.MAIL_EXPIRED);
        assertNotNull(expired);
        b.mail().applyRemoteEvent(expired);
        assertEquals(bSenderBefore, b.store().liveBalance(SENDER), 1e-9, "the remote expiry never pays — it only marks");
    }

    // ------------------------------------------------------------ the compensation fund

    @Test
    void settlePaysCoveredPartsAndCapsAtTheFund() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 100, List.of(foreignSword()), 100, T0 + 1);
        assertTrue(sent.ok(), String.valueOf(sent.refusal()));
        assertEquals(900.0, a.store().liveBalance(SENDER), 1e-9);
        var res = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60), new MailService.LostPart("somemod:Rage II", 60)), T0 + 2);
        assertTrue(res.ok(), String.valueOf(res.refusal()));
        assertEquals(List.of(60.0, 40.0), res.paidPerPart(), "each part pays its book value up to what the fund still holds — never more");
        assertEquals(100.0, res.paidTotal());
        assertEquals(100.0, a.store().liveBalance(RECIP), 1e-9);
        assertTrue(sent.piece().attachmentDelivered(0), "taking money settles the whole item");
        assertEquals(MailPiece.FORM_COPY, sent.piece().deliveredForms().get(0));
        var again = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 3);
        assertFalse(again.ok(), "an item settles exactly once — the original is spent");
        assertEquals(100.0, a.store().liveBalance(RECIP), 1e-9);
    }

    @Test
    void settleRefusesWhenTheFundCoversNothing() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 0, List.of(foreignSword()), 100, T0 + 1);
        assertTrue(sent.ok());
        var res = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 2);
        assertFalse(res.ok(), "settling for zero would burn the original for nothing — the escrow stands");
        assertFalse(sent.piece().attachmentDelivered(0));
        assertEquals(0.0, a.store().liveBalance(RECIP), 1e-9);
    }

    @Test
    void heldItemSettlesForItsBookValue() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 500, List.of(foreignSword()), 100, T0 + 1);
        assertTrue(sent.ok());
        var res = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COMPENSATED,
                List.of(new MailService.LostPart("Dragonslayer ×1 (the whole item)", 300)), T0 + 2);
        assertTrue(res.ok(), String.valueOf(res.refusal()));
        assertEquals(300.0, res.paidTotal());
        assertEquals(MailPiece.FORM_COMPENSATED, sent.piece().deliveredForms().get(0));
        // The mail is now fully claimed: the unspent 200 of fund went home to the sender in the same act.
        assertEquals(200.0, res.fundReturnedToSender(), 1e-9);
        assertEquals(700.0, a.store().liveBalance(SENDER), 1e-9, "1000 − 500 escrowed + 200 returned");
    }

    @Test
    void unspentFundReturnsWhenTheMailCompletes() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 10, 100, List.of(), 100, T0 + 1);
        assertTrue(sent.ok());
        assertEquals(890.0, a.store().liveBalance(SENDER), 1e-9);
        assertTrue(a.mail().claimMoney(RECIP, sent.piece().id(), T0 + 2).ok());
        assertEquals(10.0, a.store().liveBalance(RECIP), 1e-9);
        assertEquals(990.0, a.store().liveBalance(SENDER), 1e-9, "the whole unspent fund returns on completion");
        assertNotNull(lastEvent(a, MarketEvent.MAIL_FUND_RETURN));
        // The return event applied remotely marks without paying. (B files a fresh
        // decoded copy of the piece — claim state is NOT in the wire form, by design.)
        World b = localWorld("b");
        double bSenderBefore = b.store().liveBalance(SENDER);
        b.mail().fileIncoming(com.argutus.market.mail.MailCodec.decode(
                com.argutus.market.mail.MailCodec.encode(sent.piece())), T0 + 1);
        b.mail().applyRemoteEvent(lastEvent(a, MarketEvent.MAIL_CLAIM));
        b.mail().applyRemoteEvent(lastEvent(a, MarketEvent.MAIL_FUND_RETURN));
        assertEquals(bSenderBefore, b.store().liveBalance(SENDER), 1e-9, "the remote fund return never pays — it only marks");
        assertEquals(0.0, b.store().liveBalance(RECIP), 1e-9);
    }

    @Test
    void replayedSettleEventPaysNothingTwice() {
        World a = localWorld("a");
        World b = localWorld("b");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 100, List.of(foreignSword()), 100, T0 + 1);
        assertTrue(sent.ok());
        var res = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 2);
        assertTrue(res.ok());
        assertEquals(60.0, a.store().liveBalance(RECIP), 1e-9);
        // B files a fresh decoded copy of the piece, then the settle claim syncs in — twice. Marking only, both times.
        b.mail().fileIncoming(com.argutus.market.mail.MailCodec.decode(
                com.argutus.market.mail.MailCodec.encode(sent.piece())), T0 + 1);
        MarketEvent settle = lastEvent(a, MarketEvent.MAIL_CLAIM);
        assertNotNull(settle);
        b.mail().applyRemoteEvent(settle);
        b.mail().applyRemoteEvent(settle);
        assertEquals(0.0, b.store().liveBalance(RECIP), 1e-9, "a replayed settle never pays twice");
        var pieceOnB = b.mail().inbox(RECIP).stream().filter(p -> p.id().equals(sent.piece().id())).findFirst().orElse(null);
        if (pieceOnB != null) {
            assertTrue(pieceOnB.attachmentDelivered(0), "but the settlement IS marked — a local settle now refuses");
            assertFalse(b.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                    List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 3).ok());
        }
    }

    @Test
    void partialClaimsLeaveTheFundForTheRemainingItems() {
        World a = localWorld("a");
        var sent = a.mail().send(SENDER, "Sender", "Recipient", "", 0, 100,
                List.of(foreignSword(), foreignSword()), 100, T0 + 1);
        assertTrue(sent.ok());
        var first = a.mail().settleItem(RECIP, sent.piece().id(), 0, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 2);
        assertTrue(first.ok());
        assertEquals(0.0, first.fundReturnedToSender(), 1e-9, "one item remains — the fund stays attached");
        assertEquals(40.0, sent.piece().fundRemaining(), 1e-9);
        var second = a.mail().settleItem(RECIP, sent.piece().id(), 1, MailPiece.FORM_COPY,
                List.of(new MailService.LostPart("Sharpness V", 60)), T0 + 3);
        assertTrue(second.ok());
        assertEquals(40.0, second.paidTotal(), "the second item draws only what the fund still holds");
        assertEquals(100.0, a.store().liveBalance(RECIP), 1e-9);
    }

    // ------------------------------------------------------------ addressing + linking + notifications

    @Test
    void npubAddressingAfterVerifiedLink() {
        FakeRelay relay = new FakeRelay();
        LocalSigner fleet = signerWith(7);
        LocalSigner player = signerWith(21);
        World b = world("b", fleet, relay, MailService.Config.defaults());
        String code = b.mail().beginLink(RECIP, player.npub(), T0);
        assertNotNull(code);
        // The proof: a NIP-17 DM FROM the player's npub TO the market npub carrying the code.
        var wrap = Nip17.wrap("link code: " + code, player, player.dmCrypto(), fleet.pubkeyHex(), T0 / 1000);
        relay.publish(wrap.toJson());
        b.mail().courierTick(T0 + 1000);
        assertEquals(player.npub(), b.mail().npubOf(RECIP), "the link completes on proof — sender + signature verified by the unwrap");
        // Addressing by that npub now resolves to the same mailbox.
        World a = world("a", fleet, relay, MailService.Config.defaults());
        a.mail().store().directoryPut(RECIP, "Recipient", player.pubkeyHex(), T0 + 1);
        var sent = a.mail().send(SENDER, "Sender", player.npub(), BODY, 5, 0, List.of(), 100, T0 + 2);
        assertTrue(sent.ok(), String.valueOf(sent.refusal()));
        assertEquals(RECIP, sent.piece().to());
    }

    @Test
    void linkChallengesRejectWrongSenderBadCodeAndExpiry() {
        FakeRelay relay = new FakeRelay();
        LocalSigner fleet = signerWith(7);
        LocalSigner player = signerWith(21);
        LocalSigner stranger = signerWith(33);
        World b = world("b", fleet, relay, MailService.Config.defaults());
        String code = b.mail().beginLink(RECIP, player.npub(), T0);
        assertNotNull(code);
        // Wrong sender: the stranger sends the right code — not their challenge.
        relay.publish(Nip17.wrap(code, stranger, stranger.dmCrypto(), fleet.pubkeyHex(), T0 / 1000).toJson());
        b.mail().courierTick(T0 + 1000);
        assertNull(b.mail().npubOf(RECIP), "a proof from the wrong npub proves nothing");
        // Bad code from the right sender.
        String bad = code.equals("000000") ? "000001" : "000000";
        relay.publish(Nip17.wrap(bad, player, player.dmCrypto(), fleet.pubkeyHex(), T0 / 1000).toJson());
        b.mail().courierTick(T0 + 2000);
        assertNull(b.mail().npubOf(RECIP), "the wrong code proves nothing");
        // The right proof, but after the challenge expired (10 minutes).
        relay.publish(Nip17.wrap(code, player, player.dmCrypto(), fleet.pubkeyHex(), T0 / 1000).toJson());
        b.mail().courierTick(T0 + 11 * 60_000);
        assertNull(b.mail().npubOf(RECIP), "an expired challenge proves nothing");
    }

    @Test
    void arrivalNotificationCarriesNoBodyAndHonoursTheToggle() {
        FakeRelay relay = new FakeRelay();
        LocalSigner fleet = signerWith(7);
        LocalSigner player = signerWith(21);
        World a = world("a", fleet, relay, MailService.Config.defaults());
        World b = world("b", fleet, relay, MailService.Config.defaults());
        b.mail().store().directoryPut(RECIP, "Recipient", player.pubkeyHex(), T0);
        var sent = a.mail().send(SENDER, "Sender", "Recipient", BODY, 5, 0, List.of(), 100, T0 + 1);
        assertTrue(sent.ok());
        b.mail().courierTick(T0 + 2);
        // A wrap addressed to the player's npub exists; unwrapped, it announces arrival — and contains no body.
        String notificationJson = null;
        for (String json : relay.stored) {
            var e = NostrEvents.parse(json);
            if (e != null && e.kind() == 1059 && e.tags().stream().anyMatch(t -> t.size() >= 2 && t.get(0).equals("p") && t.get(1).equals(player.pubkeyHex()))) {
                notificationJson = json;
            }
        }
        assertNotNull(notificationJson, "a linked player gets an arrival notification");
        var unwrapped = Nip17.unwrap(NostrEvents.parse(notificationJson), player.dmCrypto());
        assertNotNull(unwrapped);
        assertTrue(unwrapped.content().contains("new mail"), unwrapped.content());
        assertFalse(unwrapped.content().contains(BODY), "the notification never carries the mail itself");

        // Toggle off: a second world with notifications disabled files silently.
        FakeRelay relay2 = new FakeRelay();
        World a2 = world("a2", fleet, relay2, MailService.Config.defaults());
        World b2 = world("b2", fleet, relay2, new MailService.Config(30L * 86_400_000, false, 9, 1000, 60_000, 600_000));
        b2.mail().store().directoryPut(RECIP, "Recipient", player.pubkeyHex(), T0);
        assertTrue(a2.mail().send(SENDER, "Sender", "Recipient", BODY, 5, 0, List.of(), 100, T0 + 1).ok());
        b2.mail().courierTick(T0 + 2);
        for (String json : relay2.stored) {
            var e = NostrEvents.parse(json);
            assertFalse(e != null && e.kind() == 1059 && e.tags().stream().anyMatch(t -> t.size() >= 2 && t.get(0).equals("p") && t.get(1).equals(player.pubkeyHex())),
                    "notifications off means no notification wrap");
        }
    }

    @Test
    void unlinkRemovesNpubAddressing() {
        World a = localWorld("a");
        a.mail().store().directoryPut(RECIP, "Recipient", signerWith(21).pubkeyHex(), T0);
        assertEquals(signerWith(21).npub(), a.mail().npubOf(RECIP));
        assertTrue(a.mail().unlink(RECIP, T0 + 1));
        assertNull(a.mail().npubOf(RECIP));
        assertTrue(a.mail().resolve("Recipient").isPresent(), "username addressing survives an unlink — unlinked players lose nothing in game");
    }
}
