package com.argutus.market.service;

import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.Bech32;
import com.argutus.market.mail.MailCourier;
import com.argutus.market.mail.MailItems;
import com.argutus.market.mail.MailPiece;
import com.argutus.market.mail.MailStore;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Cross-server mail (§M17, 0.3.0): the service layer. Bukkit-
 * free — the command layer owns inventories and item stacks;
 * this class owns mailboxes, escrow money, claims, expiry, the
 * identity directory, and npub linking.
 *
 * MONEY DISCIPLINE: a send debits the sender into the piece
 * (escrow is the piece record itself); a claim credits the
 * recipient; an expiry credits the sender back. Every one of
 * those acts is fenced so it lands EXACTLY ONCE: claims check
 * the piece's flags before paying and set them in the same
 * breath; claim/expiry events that sync in from a sister
 * instance only ever MARK state here — the paying happened on
 * the instance that took the claim — and a claim that outran
 * its wrap is remembered as a pending claim and applied at
 * filing time. Replayed events change nothing twice.
 *
 * The receipt log hears METADATA only (MAIL_SENT / MAIL_CLAIM
 * / MAIL_DELIVERED / MAIL_EXPIRED / DIRECTORY_UPDATE): ids,
 * parties, amounts, counts. Bodies and item payloads travel
 * exclusively inside NIP-17 wraps (MailCourier).
 */
public final class MailService {

    public record Config(long expiryMillis, boolean notifyLinked, int maxAttachments,
                         int maxBodyChars, long outboxRetryMillis, long linkChallengeMillis) {
        public static Config defaults() {
            return new Config(30L * 24 * 3_600_000L, true, 9, 1000, 60_000L, 10L * 60_000L);
        }
    }

    public record SendResult(boolean ok, String refusal, MailPiece piece, boolean componentWarning) {
        static SendResult refuse(String why) { return new SendResult(false, why, null, false); }
    }

    public record MoneyClaim(boolean ok, String refusal, double amount) {
        static MoneyClaim refuse(String why) { return new MoneyClaim(false, why, 0); }
    }

    /** One part a settlement pays for: a display label and its book value (MailItems.lostParts computes them). */
    public record LostPart(String label, double value) {}

    /**
     * The outcome of a settlement claim: how much the fund
     * paid in total, what each part actually received (parallel
     * to the parts given — a part the fund could not cover
     * shows its shortfall honestly), and how much unspent fund
     * went home to the sender because this act completed the
     * mail.
     */
    public record SettleResult(boolean ok, String refusal, double paidTotal, List<Double> paidPerPart,
                               double fundReturnedToSender) {
        static SettleResult refuse(String why) { return new SettleResult(false, why, 0, List.of(), 0); }
    }

    private final MailStore store;
    private final MarketService market;
    private final MailCourier courier; // nullable: no relays/identity crypto → mail stays on this instance
    private final Config config;
    private final Logger logger;
    private final Map<String, Long> outboxAttempts = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public MailService(MailStore store, MarketService market, MailCourier courier, Config config, Logger logger) {
        this.store = store;
        this.market = market;
        this.courier = courier;
        this.config = config;
        this.logger = logger;
    }

    public MailStore store() { return store; }

    public boolean courierActive() { return courier != null && courier.canSend(); }

    // ------------------------------------------------------------ the identity directory

    /** A name sighting (join, send, claim): refresh the directory and broadcast it when it changed. */
    public void observeName(UUID player, String name, long nowMillis) {
        if (player == null || name == null || name.isBlank()) return;
        var prev = store.directoryEntry(player);
        if (prev != null && prev.name().equals(name)) return;
        store.directoryPut(player, name, null, nowMillis);
        emitDirectory(player, nowMillis);
        store.save();
    }

    /** Resolve an address: an npub (linked) or a Minecraft username (directory) → the mailbox UUID. */
    public Optional<UUID> resolve(String target) {
        if (target == null || target.isBlank()) return Optional.empty();
        String t = target.trim();
        if (t.startsWith("npub1")) {
            try {
                String hex = MarketEvent.hex(Bech32.keyBytes(t, "npub"));
                return Optional.ofNullable(store.byNpub(hex));
            } catch (RuntimeException bad) {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(store.byName(t));
    }

    public String nameOf(UUID player) {
        var e = store.directoryEntry(player);
        return e == null ? null : e.name();
    }

    public String npubOf(UUID player) {
        var e = store.directoryEntry(player);
        if (e == null || e.npubHex() == null || e.npubHex().isEmpty()) return null;
        return Bech32.npubOf(MarketEvent.unhex(e.npubHex()));
    }

    private void emitDirectory(UUID player, long nowMillis) {
        var e = store.directoryEntry(player);
        if (e == null) return;
        Map<String, String> d = new LinkedHashMap<>();
        d.put("player", player.toString());
        d.put("name", e.name());
        d.put("npub", e.npubHex() == null ? "" : e.npubHex());
        d.put("stamp", String.valueOf(e.stamp()));
        market.noteExternalEvent(MarketEvent.DIRECTORY_UPDATE, d);
    }

    // ------------------------------------------------------------ npub linking (proof by DM, never a secret)

    /**
     * Begin a link: mint a one-time code for (player, npub). The
     * player proves control by sending the code in a NIP-17 DM
     * FROM that npub to the market npub — the courier's inbox
     * judges it (completeLinkFromProof). The plugin never asks
     * for, accepts, or transmits an nsec.
     */
    public String beginLink(UUID player, String npubText, long nowMillis) {
        String hex;
        try {
            hex = MarketEvent.hex(Bech32.keyBytes(npubText == null ? "" : npubText.trim(), "npub"));
        } catch (RuntimeException bad) {
            return null;
        }
        String code = String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1_000_000));
        store.putChallenge(player, new MailStore.Challenge(hex, code, nowMillis + config.linkChallengeMillis()));
        store.save();
        return code;
    }

    /** Judge one inbox proof: sender npub + a live challenge carrying the code in the content. Returns the linked player. */
    public Optional<UUID> completeLinkFromProof(String senderPubkeyHex, String content, long nowMillis) {
        if (senderPubkeyHex == null || content == null) return Optional.empty();
        String code = null;
        for (String token : content.trim().split("\\s+")) {
            if (token.matches("\\d{6}")) { code = token; break; }
        }
        if (code == null) return Optional.empty();
        UUID player = store.matchChallenge(senderPubkeyHex, code, nowMillis);
        if (player == null) return Optional.empty();
        store.clearChallenge(player);
        var prev = store.directoryEntry(player);
        store.directoryPut(player, prev == null ? "" : prev.name(), senderPubkeyHex, nowMillis);
        emitDirectory(player, nowMillis);
        store.save();
        logger.info("ArgutusMarket mail: linked " + player + " to their npub (proof by NIP-17 DM).");
        return Optional.of(player);
    }

    public boolean unlink(UUID player, long nowMillis) {
        var prev = store.directoryEntry(player);
        if (prev == null || prev.npubHex() == null || prev.npubHex().isEmpty()) return false;
        store.directoryPut(player, prev.name(), "", nowMillis); // "" = unlinked, everywhere downstream
        emitDirectory(player, nowMillis);
        store.save();
        return true;
    }

    // ------------------------------------------------------------ sending

    public SendResult send(UUID from, String fromName, String targetRef, String body, double money, double fund,
                           List<MailPiece.Attachment> attachments, long day, long nowMillis) {
        Optional<UUID> toOpt = resolve(targetRef);
        if (toOpt.isEmpty()) {
            return SendResult.refuse("No mailbox for '" + targetRef + "' — use a Minecraft username this market has seen, or a linked npub.");
        }
        UUID to = toOpt.get();
        if (to.equals(from)) return SendResult.refuse("You cannot mail yourself.");
        String text = body == null ? "" : body;
        if (text.length() > config.maxBodyChars()) {
            return SendResult.refuse("That message is too long (" + text.length() + " > " + config.maxBodyChars() + " characters).");
        }
        List<MailPiece.Attachment> atts = attachments == null ? List.of() : attachments;
        if (atts.size() > config.maxAttachments()) {
            return SendResult.refuse("Too many attachments (" + atts.size() + " > " + config.maxAttachments() + ").");
        }
        if (money < 0) return SendResult.refuse("Money attached must not be negative.");
        if (fund < 0) return SendResult.refuse("The compensation fund must not be negative.");
        double escrow = money + fund; // the fund escrows from the sender exactly like the money attachment — it is the sender's coin, never minted
        if (escrow > 0) {
            String gate = market.gateError(day);
            if (gate != null) return SendResult.refuse(gate.replace("§c", "").replace("§e", ""));
            if (!market.tradingEnabled()) return SendResult.refuse(MarketService.TRADING_OFF_REFUSAL);
            if (market.providerBlocked()) return SendResult.refuse("The market is read-only (Vault provider conflict) — money mail is unavailable until the operator resolves it.");
            if (!debit(from, escrow)) {
                return SendResult.refuse("Not enough money: attaching " + MarketService.fmt(escrow)
                        + " (money + compensation fund) needs a balance of at least that; yours is " + MarketService.fmt(market.displayedBalance(from)) + ".");
            }
        }
        String toName = nameOf(to);
        MailPiece piece = new MailPiece(UUID.randomUUID(), from, fromName, to, toName == null ? targetRef : toName,
                nowMillis, nowMillis + config.expiryMillis(), text, money, fund, atts);
        store.file(piece);
        store.outboxAdd(piece.id());
        store.save();
        publishPiece(piece, nowMillis);
        boolean warning = atts.stream().anyMatch(MailItems::needsSendWarning);
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", piece.id().toString());
        d.put("from", from.toString());
        d.put("to", to.toString());
        d.put("money", com.argutus.market.event.EventData.num(money));
        d.put("fund", com.argutus.market.event.EventData.num(fund));
        d.put("items", String.valueOf(atts.size()));
        d.put("expiry", String.valueOf(piece.expiresAtMillis()));
        market.noteExternalEvent(MarketEvent.MAIL_SENT, d);
        return new SendResult(true, null, piece, warning);
    }

    private void publishPiece(MailPiece piece, long nowMillis) {
        outboxAttempts.put(piece.id().toString(), nowMillis);
        if (courier != null) courier.sendPiece(piece);
    }

    // ------------------------------------------------------------ receiving (the courier tick)

    /**
     * One courier cycle: fetch the DM inbox (mail wraps file;
     * foreign wraps are judged as link proofs), then retry the
     * outbox pieces whose delivery has not been acknowledged.
     * Blocking transport I/O — the host runs this off the
     * server thread. Returns how many pieces were newly filed.
     */
    public int courierTick(long nowMillis) {
        int filed = 0;
        if (courier != null) {
            var inbox = courier.fetchInbox(100);
            for (MailPiece piece : inbox.pieces()) {
                if (fileIncoming(piece, nowMillis)) filed++;
            }
            for (MailCourier.LinkProof proof : inbox.proofs()) {
                completeLinkFromProof(proof.senderPubkeyHex(), proof.content(), nowMillis);
            }
            for (String idText : store.outboxIds()) {
                Long last = outboxAttempts.get(idText);
                if (last != null && nowMillis - last < config.outboxRetryMillis()) continue;
                MailPiece piece = null;
                try { piece = store.piece(UUID.fromString(idText)); } catch (IllegalArgumentException ignored) {}
                if (piece == null) { store.outboxRemove(idText); continue; }
                outboxAttempts.put(idText, nowMillis);
                courier.sendPiece(piece);
            }
        }
        fundReturnSweep();
        return filed;
    }

    /**
     * File a piece that arrived by wrap. Idempotent (the store's
     * seen set), pending-claim aware (a claim that synced in
     * first is applied, never re-paid), and the arrival point
     * for linked-npub notifications: a notification goes out —
     * arrival only, never the body — when the recipient has a
     * linked npub and notifications are on.
     */
    public boolean fileIncoming(MailPiece piece, long nowMillis) {
        var pending = store.takePendingClaim(piece.id().toString());
        if (!store.file(piece)) return false;
        if (pending != null) {
            if (pending.money()) piece.setMoneyClaimed(true);
            pending.forms().forEach(piece::markDelivered);
            if (pending.fundPaid() > 0) piece.addFundPaid(pending.fundPaid());
            if (pending.fundReturned()) piece.setFundReturned(true);
            if (pending.expired()) {
                store.markExpiryProcessed(piece.id().toString());
                store.removePiece(piece.id());
                store.save();
                return true;
            }
            closeIfComplete(piece);
        }
        store.save();
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", piece.id().toString());
        market.noteExternalEvent(MarketEvent.MAIL_DELIVERED, d);
        if (config.notifyLinked() && courier != null) {
            var entry = store.directoryEntry(piece.to());
            if (entry != null && entry.npubHex() != null && !entry.npubHex().isEmpty()) {
                String npub = Bech32.npubOf(MarketEvent.unhex(entry.npubHex()));
                courier.sendNotification(entry.npubHex(),
                        "You have new mail from " + piece.fromName() + " on Argutus Market — check /mail inbox in game. (Notification only; the mail itself stays in game.)");
                logger.fine("ArgutusMarket mail: arrival notification sent to " + npub + ".");
            }
        }
        return true;
    }

    // ------------------------------------------------------------ claiming

    public List<MailPiece> inbox(UUID player) { return store.piecesFor(player); }

    public int unreadCount(UUID player) {
        int n = 0;
        for (MailPiece p : store.piecesFor(player)) if (!p.read()) n++;
        return n;
    }

    public void markRead(UUID claimer, UUID mailId) {
        MailPiece p = store.piece(mailId);
        if (p != null && p.to().equals(claimer) && !p.read()) {
            p.setRead(true);
            store.save();
        }
    }

    /** Claim a piece's money: credited exactly once — the flag is checked before paying and set in the same breath; a replayed claim event only ever marks. */
    public MoneyClaim claimMoney(UUID claimer, UUID mailId, long nowMillis) {
        MailPiece p = store.piece(mailId);
        if (p == null) return MoneyClaim.refuse("That mail isn't in your mailbox here.");
        if (!p.to().equals(claimer)) return MoneyClaim.refuse("That mail isn't addressed to you.");
        if (p.money() <= 0 || p.moneyClaimed()) return MoneyClaim.refuse("That mail has no unclaimed money on it.");
        if (!credit(claimer, p.money())) {
            return MoneyClaim.refuse("The payment could not be delivered right now — the money stays on the mail.");
        }
        p.setMoneyClaimed(true);
        returnFundIfDone(p);
        closeIfComplete(p);
        store.save();
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", p.id().toString());
        d.put("claim", "money");
        d.put("by", claimer.toString());
        d.put("amount", com.argutus.market.event.EventData.num(p.money()));
        market.noteExternalEvent(MarketEvent.MAIL_CLAIM, d);
        return new MoneyClaim(true, null, p.money());
    }

    /**
     * Record item deliveries the command layer physically made
     * (each index with the form taken — "exact" or "copy").
     * Refuses indexes already delivered: an attachment's claim
     * is spent exactly once, in exactly one form; the other
     * form is burned by the same act.
     */
    public boolean markItemsDelivered(UUID claimer, UUID mailId, Map<Integer, String> forms, long nowMillis) {
        MailPiece p = store.piece(mailId);
        if (p == null || !p.to().equals(claimer) || forms == null || forms.isEmpty()) return false;
        for (Integer idx : forms.keySet()) {
            if (idx == null || p.attachmentDelivered(idx)) return false;
        }
        forms.forEach(p::markDelivered);
        returnFundIfDone(p);
        closeIfComplete(p);
        store.save();
        StringBuilder enc = new StringBuilder();
        forms.forEach((i, f) -> {
            if (enc.length() > 0) enc.append(';');
            enc.append(i).append(':').append(f);
        });
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", p.id().toString());
        d.put("claim", "items");
        d.put("by", claimer.toString());
        d.put("forms", enc.toString());
        market.noteExternalEvent(MarketEvent.MAIL_CLAIM, d);
        return true;
    }

    /**
     * Settle ONE attachment against the compensation fund
     * (Tyler's compensation ruling): the recipient takes the
     * crossed copy (form "copy" — the command layer physically
     * hands it over after this act succeeds) or, when the base
     * item cannot exist here, the item's book value instead of
     * the item (form "compensated"). Each lost part is paid
     * its book value up to what the fund still holds — never
     * more, and the system never mints the difference. Taking
     * money for any part settles the WHOLE attachment: its
     * claim is spent in this form, the exact original burned,
     * by the same markDelivered fence as every other claim.
     *
     * Refuses when the fund can pay nothing toward a valued
     * loss — settling for zero would burn the original for
     * nothing, so the escrow stands instead.
     */
    public SettleResult settleItem(UUID claimer, UUID mailId, int itemIndex, String form,
                                   List<LostPart> parts, long nowMillis) {
        MailPiece p = store.piece(mailId);
        if (p == null) return SettleResult.refuse("That mail isn't in your mailbox here.");
        if (!p.to().equals(claimer)) return SettleResult.refuse("That mail isn't addressed to you.");
        if (itemIndex < 0 || itemIndex >= p.attachments().size()) return SettleResult.refuse("That mail has no such attachment.");
        if (p.attachmentDelivered(itemIndex)) return SettleResult.refuse("That item's claim is already spent — an item settles exactly once.");
        List<LostPart> valued = parts == null ? List.of() : parts;
        double remaining = p.fundRemaining();
        List<Double> paidPerPart = new java.util.ArrayList<>();
        double paidTotal = 0;
        double valuedTotal = 0;
        for (LostPart part : valued) {
            double value = Math.max(0, part.value());
            valuedTotal += value;
            double pay = Math.min(value, Math.max(0, remaining - paidTotal));
            paidPerPart.add(pay);
            paidTotal += pay;
        }
        if (valuedTotal > 0 && paidTotal <= 0) {
            return SettleResult.refuse("The compensation fund cannot cover any of that loss — the exact original stays in escrow, unspent.");
        }
        if (paidTotal > 0 && !credit(claimer, paidTotal)) {
            return SettleResult.refuse("The settlement could not be paid right now — nothing was settled; the item and the fund are untouched.");
        }
        p.addFundPaid(paidTotal);
        if (!p.markDelivered(itemIndex, form)) { // unreachable after the fence above; kept as the exactly-once guard
            return SettleResult.refuse("That item's claim is already spent — an item settles exactly once.");
        }
        double fundHome = returnFundIfDone(p);
        closeIfComplete(p);
        store.save();
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", p.id().toString());
        d.put("claim", "settle");
        d.put("by", claimer.toString());
        d.put("forms", itemIndex + ":" + form);
        d.put("fund", com.argutus.market.event.EventData.num(paidTotal));
        market.noteExternalEvent(MarketEvent.MAIL_CLAIM, d);
        return new SettleResult(true, null, paidTotal, paidPerPart, fundHome);
    }

    /**
     * The fund's trip home: when a mail is FULLY claimed, the
     * unspent remainder returns to the sender — credited here,
     * announced as MAIL_FUND_RETURN so sister instances mark
     * instead of paying twice. Returns the amount sent home
     * (0 when there was nothing, or when the credit could not
     * land — the sweep retries, the flag unset). A mail with
     * no remainder is simply marked settled.
     */
    public double returnFundIfDone(MailPiece p) {
        if (p == null || !p.complete() || p.fundReturned()) return 0;
        double remainder = p.fundRemaining();
        if (remainder <= 0) {
            p.setFundReturned(true);
            return 0;
        }
        if (!credit(p.from(), remainder)) return 0;
        p.setFundReturned(true);
        Map<String, String> d = new LinkedHashMap<>();
        d.put("id", p.id().toString());
        d.put("amount", com.argutus.market.event.EventData.num(remainder));
        d.put("to", p.from().toString());
        market.noteExternalEvent(MarketEvent.MAIL_FUND_RETURN, d);
        return remainder;
    }

    /** Retry fund returns whose credit could not land at claim time (runs on the courier tick). */
    public int fundReturnSweep() {
        int done = 0;
        for (MailPiece p : store.allPieces()) {
            if (!p.complete() || p.fundReturned()) continue;
            returnFundIfDone(p);
            if (p.fundReturned()) { closeIfComplete(p); done++; }
        }
        if (done > 0) store.save();
        return done;
    }

    private void closeIfComplete(MailPiece p) {
        // A completed mail leaves the desk only once its fund is settled too (returned, or nothing left in it).
        if (p.complete() && (p.fundReturned() || p.fundRemaining() <= 0)) store.removePiece(p.id());
    }

    // ------------------------------------------------------------ expiry: refund + return, exactly once

    /**
     * The expiry pass: pieces past their expiry with anything
     * unclaimed settle back to the SENDER — unclaimed money is
     * refunded directly; undelivered items return as a return
     * mail. The processed set is the fence: the pass marks
     * before it pays, a MAIL_EXPIRED that syncs in marks without
     * paying, and a replayed pass finds nothing to do.
     */
    public int expiryPass(long nowMillis) {
        int settled = 0;
        for (MailPiece p : store.allPieces()) {
            if (!p.expired(nowMillis)) continue;
            String idText = p.id().toString();
            if (store.expiryProcessed(idText)) {
                store.removePiece(p.id());
                continue;
            }
            double refund = 0;
            if (!p.moneyClaimed() && p.money() > 0) {
                if (!credit(p.from(), p.money())) continue; // undeliverable right now — retry next pass, unmarked
                refund = p.money();
            }
            double fundHome = 0;
            if (p.fundRemaining() > 0) {
                // The unspent compensation fund goes home on expiry too — all of it, since the items themselves return by mail.
                if (!credit(p.from(), p.fundRemaining())) continue; // retry next pass, unmarked
                fundHome = p.fundRemaining();
            }
            p.setFundReturned(true);
            store.markExpiryProcessed(idText);
            List<MailPiece.Attachment> undelivered = new java.util.ArrayList<>();
            for (int i = 0; i < p.attachments().size(); i++) {
                if (!p.attachmentDelivered(i)) undelivered.add(p.attachments().get(i));
            }
            store.removePiece(p.id());
            if (!undelivered.isEmpty()) {
                MailPiece back = new MailPiece(UUID.randomUUID(), p.to(), p.toName(), p.from(), p.fromName(),
                        nowMillis, nowMillis + config.expiryMillis(),
                        "Returned unclaimed mail: these items came back because the mail to "
                                + (p.toName().isBlank() ? "its recipient" : p.toName()) + " expired unclaimed.",
                        0, undelivered);
                store.file(back);
                store.outboxAdd(back.id());
                publishPiece(back, nowMillis);
                Map<String, String> rd = new LinkedHashMap<>();
                rd.put("id", back.id().toString());
                rd.put("from", back.from().toString());
                rd.put("to", back.to().toString());
                rd.put("money", "0");
                rd.put("items", String.valueOf(undelivered.size()));
                rd.put("expiry", String.valueOf(back.expiresAtMillis()));
                rd.put("returned", p.id().toString());
                market.noteExternalEvent(MarketEvent.MAIL_SENT, rd);
            }
            store.save();
            Map<String, String> d = new LinkedHashMap<>();
            d.put("id", idText);
            d.put("refund", com.argutus.market.event.EventData.num(refund));
            d.put("fund", com.argutus.market.event.EventData.num(fundHome));
            d.put("returned", String.valueOf(undelivered.size()));
            market.noteExternalEvent(MarketEvent.MAIL_EXPIRED, d);
            settled++;
        }
        return settled;
    }

    // ------------------------------------------------------------ remote application (the sync engine's extra applier)

    /**
     * Apply a mail-shaped receipt event that synced in from a
     * sister instance. Marking only — money moved on the
     * instance that took the act; this side just learns the
     * state, so a second claim here refuses and a replay pays
     * nothing twice.
     */
    public void applyRemoteEvent(MarketEvent e) {
        Map<String, String> d = e.data();
        switch (e.type()) {
            case MarketEvent.MAIL_CLAIM -> {
                String idText = d.getOrDefault("id", "");
                Map<Integer, String> forms = parseForms(d.getOrDefault("forms", ""));
                boolean money = "money".equals(d.getOrDefault("claim", ""));
                double fundPaid = parseAmount(d.get("fund"));
                MailPiece p = null;
                try { p = store.piece(UUID.fromString(idText)); } catch (IllegalArgumentException ignored) {}
                if (p == null) {
                    store.recordPendingClaim(idText, new MailStore.PendingClaim(money, forms, false, fundPaid, false));
                } else {
                    if (money) p.setMoneyClaimed(true);
                    forms.forEach(p::markDelivered);
                    if (fundPaid > 0) p.addFundPaid(fundPaid);
                    closeIfComplete(p);
                }
                store.save();
            }
            case MarketEvent.MAIL_FUND_RETURN -> {
                // Marking only: the remainder was credited to the sender on the instance that completed the mail.
                String idText = d.getOrDefault("id", "");
                MailPiece p = null;
                try { p = store.piece(UUID.fromString(idText)); } catch (IllegalArgumentException ignored) {}
                if (p == null) {
                    store.recordPendingClaim(idText, new MailStore.PendingClaim(false, Map.of(), false, 0, true));
                } else {
                    p.setFundReturned(true);
                    closeIfComplete(p);
                }
                store.save();
            }
            case MarketEvent.MAIL_DELIVERED -> store.outboxRemove(d.getOrDefault("id", ""));
            case MarketEvent.MAIL_EXPIRED -> {
                String idText = d.getOrDefault("id", "");
                store.markExpiryProcessed(idText);
                try {
                    MailPiece p = store.piece(UUID.fromString(idText));
                    if (p != null) store.removePiece(p.id());
                } catch (IllegalArgumentException ignored) {}
                store.save();
            }
            case MarketEvent.DIRECTORY_UPDATE -> {
                try {
                    UUID player = UUID.fromString(d.getOrDefault("player", ""));
                    String npub = d.getOrDefault("npub", "");
                    long stamp = Long.parseLong(d.getOrDefault("stamp", "0"));
                    var prev = store.directoryEntry(player);
                    store.directoryPut(player, d.getOrDefault("name", ""), npub.isEmpty() ? null : npub, stamp);
                    // An unlink travels as npub="" — directoryPut keeps the old npub on null, so clear explicitly when the event says so:
                    if (npub.isEmpty() && prev != null && prev.npubHex() != null) {
                        store.directoryPut(player, d.getOrDefault("name", ""), "", stamp);
                    }
                    store.save();
                } catch (RuntimeException ignored) {}
            }
            default -> { /* MAIL_SENT and anything else: evidence only */ }
        }
    }

    private static double parseAmount(String text) {
        if (text == null) return 0;
        try { return Math.max(0, Double.parseDouble(text)); } catch (NumberFormatException bad) { return 0; }
    }

    private static Map<Integer, String> parseForms(String encoded) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return out;
        for (String part : encoded.split(";")) {
            int colon = part.indexOf(':');
            if (colon < 0) continue;
            try { out.put(Integer.parseInt(part.substring(0, colon)), part.substring(colon + 1)); }
            catch (NumberFormatException ignored) {}
        }
        return out;
    }

    // ------------------------------------------------------------ money legs (the market's books, by state)

    private boolean debit(UUID player, double amount) {
        if (market.state() == MarketService.State.OUTAGE) return market.store().ledgerDebit(player, amount);
        return market.economy().withdraw(player, amount);
    }

    private boolean credit(UUID player, double amount) {
        if (market.state() == MarketService.State.OUTAGE) {
            market.store().ledgerCredit(player, amount);
            return true;
        }
        return market.economy().deposit(player, amount);
    }
}
