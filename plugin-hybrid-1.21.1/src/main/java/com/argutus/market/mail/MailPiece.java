package com.argutus.market.mail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One piece of cross-server mail (SPEC §M17, 0.3.0): text,
 * money, and item attachments, addressed to a player's UUID
 * mailbox and deliverable on ANY connected market instance.
 *
 * The content travels between instances ONLY as a NIP-17
 * gift-wrapped payload (MailCodec's encoding, MailCourier's
 * transport) — the receipt log carries metadata about mail
 * (sent / claimed / delivered / expired), never its body or
 * its items.
 *
 * Claim state is per part: money claims once, and each
 * attachment is delivered in exactly one FORM ("exact" — the
 * escrowed original stack — or "copy" — the crossed
 * reconstruction from its portable form); taking either form
 * spends that attachment's claim and burns the other form.
 */
public final class MailPiece {

    /**
     * One item attachment, captured BOTH ways at send time
     * (Tyler's try-and-warn rule, §M17):
     *
     *  PORTABLE FORM — registry key + count, enchantments as
     *  (enchant book key → level), display name / lore as plain
     *  text, damage as a fraction of max durability, an
     *  unbreakable flag, and any further components the sender
     *  could map generically by key (string-valued). This is
     *  what a crossed copy is rebuilt from on a platform that
     *  cannot read the original stack.
     *
     *  EXACT FORM — the serialized stack + the platform tag
     *  that wrote it. Null for plain items (key + count IS
     *  their exact form). Deliverable only where the platform
     *  tag matches (or the stack deserializes cleanly — the
     *  caller's check, never a corruption path).
     */
    public record Attachment(
            String key,
            int count,
            Map<String, Integer> enchants,
            String displayName,
            List<String> lore,
            double damageFraction,
            boolean unbreakable,
            Map<String, String> components,
            String exactPlatform,
            String exactData,
            String display) {

        public Attachment {
            enchants = enchants == null ? Map.of() : Map.copyOf(enchants);
            lore = lore == null ? List.of() : List.copyOf(lore);
            components = components == null ? Map.of() : Map.copyOf(components);
        }

        /** Component-bearing = carries an exact form (enchants, names, NBT — anything past key + count). Drives the send-time warning. */
        public boolean componentBearing() { return exactData != null; }

        /** A plain attachment: key + count is the whole truth; it reconstructs anywhere the key exists. */
        public boolean plain() { return exactData == null; }
    }

    public static final String FORM_EXACT = "exact";
    public static final String FORM_COPY = "copy";
    /** The attachment was settled for compensation money instead of delivered (base key missing, or its losses bought out) — the claim is spent either way. */
    public static final String FORM_COMPENSATED = "compensated";

    private final UUID id;
    private final UUID from;
    private final String fromName;
    private final UUID to;
    private final String toName;
    private final long createdAtMillis;
    private final long expiresAtMillis;
    private final String body;
    private final double money;
    /**
     * The sender-funded CROSSING INSURANCE (§M17, Tyler's
     * compensation ruling 2026-12-06): coin escrowed with the
     * mail, over and above the money attachment, from which a
     * recipient may be paid book value for parts of an item
     * that could not cross. The system never mints this money —
     * it is the sender's, escrowed at send; what is not paid
     * out returns to the sender when the mail is fully claimed
     * or expires. fundPaid tracks what claims have drawn;
     * fundReturned fences the remainder's trip home.
     */
    private final double fund;
    private double fundPaid;
    private boolean fundReturned;
    private final List<Attachment> attachments;
    private boolean moneyClaimed;
    private boolean read;
    /** attachment index → form taken ("exact" | "copy"). An index absent here is undelivered. */
    private final Map<Integer, String> deliveredForms = new TreeMap<>();

    public MailPiece(UUID id, UUID from, String fromName, UUID to, String toName,
                     long createdAtMillis, long expiresAtMillis, String body, double money,
                     List<Attachment> attachments) {
        this(id, from, fromName, to, toName, createdAtMillis, expiresAtMillis, body, money, 0, attachments);
    }

    public MailPiece(UUID id, UUID from, String fromName, UUID to, String toName,
                     long createdAtMillis, long expiresAtMillis, String body, double money, double fund,
                     List<Attachment> attachments) {
        this.id = id;
        this.from = from;
        this.fromName = fromName == null ? "" : fromName;
        this.to = to;
        this.toName = toName == null ? "" : toName;
        this.createdAtMillis = createdAtMillis;
        this.expiresAtMillis = expiresAtMillis;
        this.body = body == null ? "" : body;
        this.money = Math.max(0, money);
        this.fund = Math.max(0, fund);
        this.fundPaid = 0;
        this.fundReturned = false;
        this.attachments = attachments == null ? List.of() : List.copyOf(attachments);
        this.moneyClaimed = this.money <= 0;
    }

    public UUID id() { return id; }
    public UUID from() { return from; }
    public String fromName() { return fromName; }
    public UUID to() { return to; }
    public String toName() { return toName; }
    public long createdAtMillis() { return createdAtMillis; }
    public long expiresAtMillis() { return expiresAtMillis; }
    public String body() { return body; }
    public double money() { return money; }

    public double fund() { return fund; }
    public double fundPaid() { return fundPaid; }
    public boolean fundReturned() { return fundReturned; }

    /** What claims can still draw on: the escrow minus what settlements already paid (and nothing once the remainder went home). */
    public double fundRemaining() {
        return fundReturned ? 0 : Math.max(0, fund - fundPaid);
    }

    /** Record a settlement payout against the fund. Callers fence exactly-once via the attachment's delivered flag. */
    public void addFundPaid(double amount) {
        if (amount > 0) fundPaid = Math.min(fund, fundPaid + amount);
    }

    public void setFundReturned(boolean returned) { this.fundReturned = returned; }
    public List<Attachment> attachments() { return attachments; }

    public boolean moneyClaimed() { return moneyClaimed; }
    public void setMoneyClaimed(boolean claimed) { this.moneyClaimed = claimed || money <= 0; }

    public boolean read() { return read; }
    public void setRead(boolean read) { this.read = read; }

    public Map<Integer, String> deliveredForms() { return Map.copyOf(deliveredForms); }

    public boolean attachmentDelivered(int index) { return deliveredForms.containsKey(index); }

    /** Record one attachment's delivery in the given form. False when it was already delivered — the exactly-once fence. */
    public boolean markDelivered(int index, String form) {
        if (index < 0 || index >= attachments.size() || deliveredForms.containsKey(index)) return false;
        deliveredForms.put(index, form);
        return true;
    }

    public void restoreDeliveredForms(Map<Integer, String> forms) {
        deliveredForms.clear();
        if (forms != null) forms.forEach((i, f) -> {
            if (i != null && i >= 0 && i < attachments.size() && f != null) deliveredForms.put(i, f);
        });
    }

    public boolean allItemsDelivered() { return deliveredForms.size() >= attachments.size(); }

    /** Fully settled: money claimed (or none) and every attachment delivered. Read state is the reader's business, not settlement's. */
    public boolean complete() { return moneyClaimed && allItemsDelivered(); }

    public boolean expired(long nowMillis) { return nowMillis >= expiresAtMillis && !complete(); }

    // ------------------------------------------------------------ persistence maps (MailStore's encoding)

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id.toString());
        m.put("from", from.toString());
        m.put("from-name", fromName);
        m.put("to", to.toString());
        m.put("to-name", toName);
        m.put("created", createdAtMillis);
        m.put("expires", expiresAtMillis);
        m.put("body", body);
        m.put("money", money);
        m.put("fund", fund);
        m.put("fund-paid", fundPaid);
        m.put("fund-returned", fundReturned);
        m.put("money-claimed", moneyClaimed);
        m.put("read", read);
        List<Object> atts = new java.util.ArrayList<>();
        for (Attachment a : attachments) atts.add(attachmentToMap(a));
        m.put("attachments", atts);
        Map<String, Object> forms = new LinkedHashMap<>();
        deliveredForms.forEach((i, f) -> forms.put(String.valueOf(i), f));
        m.put("delivered-forms", forms);
        return m;
    }

    public static Map<String, Object> attachmentToMap(Attachment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", a.key());
        m.put("count", a.count());
        Map<String, Object> ench = new LinkedHashMap<>();
        a.enchants().forEach((k, v) -> ench.put(k, v));
        m.put("enchants", ench);
        if (a.displayName() != null) m.put("name", a.displayName());
        m.put("lore", new java.util.ArrayList<>(a.lore()));
        m.put("damage", a.damageFraction());
        m.put("unbreakable", a.unbreakable());
        m.put("components", new LinkedHashMap<>(a.components()));
        if (a.exactPlatform() != null) m.put("exact-platform", a.exactPlatform());
        if (a.exactData() != null) m.put("exact-data", a.exactData());
        m.put("display", a.display());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static Attachment attachmentFromMap(Map<String, Object> m) {
        if (m == null) return null;
        Map<String, Integer> ench = new LinkedHashMap<>();
        if (m.get("enchants") instanceof Map<?, ?> em) {
            em.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) ench.put(ks, vn.intValue()); });
        }
        List<String> lore = new java.util.ArrayList<>();
        if (m.get("lore") instanceof List<?> ll) for (Object o : ll) if (o != null) lore.add(String.valueOf(o));
        Map<String, String> comps = new LinkedHashMap<>();
        if (m.get("components") instanceof Map<?, ?> cm) {
            cm.forEach((k, v) -> { if (k instanceof String ks && v != null) comps.put(ks, String.valueOf(v)); });
        }
        return new Attachment(
                String.valueOf(m.getOrDefault("key", "")),
                m.get("count") instanceof Number n ? n.intValue() : 0,
                ench,
                m.get("name") instanceof String s ? s : null,
                lore,
                m.get("damage") instanceof Number dn ? dn.doubleValue() : 0,
                Boolean.TRUE.equals(m.get("unbreakable")),
                comps,
                m.get("exact-platform") instanceof String ep ? ep : null,
                m.get("exact-data") instanceof String ed ? ed : null,
                String.valueOf(m.getOrDefault("display", "")));
    }

    @SuppressWarnings("unchecked")
    public static MailPiece fromMap(Map<String, Object> m) {
        if (m == null) return null;
        try {
            List<Attachment> atts = new java.util.ArrayList<>();
            if (m.get("attachments") instanceof List<?> list) {
                for (Object o : list) if (o instanceof Map<?, ?> am) atts.add(attachmentFromMap((Map<String, Object>) am));
            }
            MailPiece p = new MailPiece(
                    UUID.fromString(String.valueOf(m.get("id"))),
                    UUID.fromString(String.valueOf(m.get("from"))),
                    String.valueOf(m.getOrDefault("from-name", "")),
                    UUID.fromString(String.valueOf(m.get("to"))),
                    String.valueOf(m.getOrDefault("to-name", "")),
                    m.get("created") instanceof Number cn ? cn.longValue() : 0,
                    m.get("expires") instanceof Number en ? en.longValue() : 0,
                    String.valueOf(m.getOrDefault("body", "")),
                    m.get("money") instanceof Number mn ? mn.doubleValue() : 0,
                    m.get("fund") instanceof Number fn ? fn.doubleValue() : 0,
                    atts);
            p.fundPaid = m.get("fund-paid") instanceof Number fpn ? Math.max(0, Math.min(p.fund, fpn.doubleValue())) : 0;
            p.fundReturned = Boolean.TRUE.equals(m.get("fund-returned"));
            p.moneyClaimed = Boolean.TRUE.equals(m.get("money-claimed")) || p.money <= 0;
            p.read = Boolean.TRUE.equals(m.get("read"));
            if (m.get("delivered-forms") instanceof Map<?, ?> fm) {
                Map<Integer, String> forms = new TreeMap<>();
                fm.forEach((k, v) -> {
                    try { forms.put(Integer.parseInt(String.valueOf(k)), String.valueOf(v)); }
                    catch (NumberFormatException ignored) {}
                });
                p.restoreDeliveredForms(forms);
            }
            return p;
        } catch (RuntimeException bad) {
            return null;
        }
    }
}
