package com.argutus.market.hook;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Reflective hook into ArgutusFactions (softdepend), house pattern
 * (§M24, 0.4.4 — the market's first Factions seam, for the faction
 * purchase tax):
 *   ArgutusFactions#manager() -> FactionManager
 *   FactionManager: claimOwnerAt(Location), byId(UUID)
 *   Faction: id(), name(), governmentId(),
 *            treasury() -> TreasuryLedger balance()/deposit(double)
 *
 * The market never writes Factions state except through the faction
 * treasury ledger — the same ledger Factions itself uses, and the
 * same seam Companies/NPCs pay state taxes through. The treasury
 * leg is unitary-aware exactly as NPCs §82 wired it: fresh-apply
 * the shared record before moving money (refuse-don't-guess if the
 * apply fails), write through after, so a fee collected on either
 * server lands on the ONE shared faction record. Where the unitary
 * seam is absent (older Factions / unitary off), the local ledger
 * is all there is — Factions' own doctrine.
 *
 * Standalone posture: with no Factions installed every lookup
 * answers wilderness and the purchase tax simply never applies —
 * the market runs exactly as it did before §M24. Transient absence
 * (load order) is never cached; only a genuine signature failure
 * hard-caches, with a distinguishing log line.
 */
public final class FactionsHook {

    /** Snapshot of the claim-owning faction at a location. */
    public record FactionInfo(UUID id, String name, String governmentId) {}

    private final Logger logger;
    private boolean resolved;
    private boolean ok;
    private boolean absentWarned;
    private boolean notReadyWarned;
    private Plugin factionsPlugin;
    private Object manager;
    private Method claimOwnerAtMethod;
    private Method byIdMethod;
    private Method fId, fName, fGov, fTreasury;
    private Method tDeposit;
    // Unitary treasury seam (NPCs §82 pattern), resolved separately
    // and OPTIONAL: absent -> the pure local path.
    private Method unitaryServiceMethod, unitaryFreshApplyMethod, unitaryWriteThroughMethod;
    private boolean unitaryTreasuryResolved;

    public FactionsHook(Logger logger) {
        this.logger = logger;
    }

    private boolean resolve() {
        if (resolved) return ok;
        Plugin plugin = Bukkit.getPluginManager().getPlugin("ArgutusFactions");
        if (plugin == null || !plugin.isEnabled()) {
            if (!absentWarned) {
                absentWarned = true;
                logger.info("ArgutusFactions not present (yet) - the market purchase tax (§M24) is off for now, will retry.");
            }
            return false;
        }
        Object mgrObj;
        try {
            mgrObj = plugin.getClass().getMethod("manager").invoke(plugin);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (!notReadyWarned) {
                notReadyWarned = true;
                logger.info("ArgutusFactions present but its manager is not ready yet - purchase tax will retry.");
            }
            return false;
        } catch (ReflectiveOperationException | RuntimeException e) {
            resolved = true;
            ok = false;
            logger.warning("ArgutusFactions signature failure (hard-cached, will not retry): "
                    + e.getMessage() + " - market purchase tax off.");
            return false;
        }
        if (mgrObj == null) {
            if (!notReadyWarned) {
                notReadyWarned = true;
                logger.info("ArgutusFactions present but its manager is not built yet - purchase tax will retry.");
            }
            return false;
        }
        try {
            factionsPlugin = plugin;
            manager = mgrObj;
            Class<?> mgr = manager.getClass();
            claimOwnerAtMethod = mgr.getMethod("claimOwnerAt", Location.class);
            byIdMethod = mgr.getMethod("byId", UUID.class);
            Class<?> factionClass = Class.forName("com.argutus.factions.model.Faction");
            fId = factionClass.getMethod("id");
            fName = factionClass.getMethod("name");
            fGov = factionClass.getMethod("governmentId");
            fTreasury = factionClass.getMethod("treasury");
            resolved = true;
            ok = true;
            logger.info("ArgutusFactions hooked - market purchase tax (§M24) live.");
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            resolved = true;
            ok = false;
            manager = null;
            logger.warning("ArgutusFactions signature failure (hard-cached, will not retry): "
                    + e.getMessage() + " - market purchase tax off.");
            return false;
        }
    }

    public boolean available() {
        return resolve();
    }

    /** The faction owning the claim at this location, or null for wilderness / no Factions. */
    public FactionInfo claimOwnerAt(Location loc) {
        if (!resolve() || loc == null) return null;
        try {
            Object faction = claimOwnerAtMethod.invoke(manager, loc);
            if (faction == null) return null;
            return new FactionInfo((UUID) fId.invoke(faction),
                    (String) fName.invoke(faction),
                    (String) fGov.invoke(faction));
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.warning("ArgutusFactions claim read failed: " + e.getMessage()
                    + " - purchase treated as wilderness (no tax).");
            return null;
        }
    }

    private boolean resolveTreasury(Object faction) {
        if (tDeposit != null) return true;
        try {
            Object treasury = fTreasury.invoke(faction);
            if (treasury == null) return false;
            tDeposit = treasury.getClass().getMethod("deposit", double.class);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private boolean resolveUnitaryTreasury() {
        if (unitaryTreasuryResolved) return unitaryServiceMethod != null;
        if (!resolve() || factionsPlugin == null) return false;
        try {
            unitaryServiceMethod = factionsPlugin.getClass().getMethod("unitary");
            Object service = unitaryServiceMethod.invoke(factionsPlugin);
            if (service == null) { unitaryTreasuryResolved = true; return false; }
            Class<?> factionClass = Class.forName("com.argutus.factions.model.Faction");
            Class<?> managerClass = Class.forName("com.argutus.factions.FactionManager");
            unitaryFreshApplyMethod = service.getClass().getMethod("freshApply", factionClass, managerClass);
            unitaryWriteThroughMethod = service.getClass().getMethod("writeThrough", factionClass, managerClass);
            unitaryTreasuryResolved = true;
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            // No unitary() at all is the expected absence; a service
            // without the pair is the same world. Local path, judged
            // once, not retried per call.
            unitaryTreasuryResolved = true;
            unitaryServiceMethod = null;
            return false;
        }
    }

    private Object unitaryService() {
        if (!resolveUnitaryTreasury()) return null;
        try {
            return unitaryServiceMethod.invoke(factionsPlugin);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Fresh-apply the shared record before moving money; false only when the seam is present but the apply failed. */
    private boolean freshApplyTreasury(Object faction) {
        Object service = unitaryService();
        if (service == null) return true;
        try {
            unitaryFreshApplyMethod.invoke(service, faction, manager);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.warning("ArgutusFactions unitary fresh-apply failed (" + e.getMessage()
                    + ") - purchase-tax deposit refused rather than judged against a stale ledger.");
            return false;
        }
    }

    /** Write the mutated faction back through the unitary merge; best-effort (Factions' save path heals), logged. */
    private void writeThroughTreasury(Object faction) {
        Object service = unitaryService();
        if (service == null) return;
        try {
            unitaryWriteThroughMethod.invoke(service, faction, manager);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.warning("ArgutusFactions unitary write-through failed (" + e.getMessage()
                    + ") - the tax stands locally; Factions' save path will write it through.");
        }
    }

    /**
     * Pay a collected purchase tax into a faction treasury.
     * True only when the deposit actually landed; the caller
     * refunds the buyer on false — money is never destroyed.
     */
    public boolean treasuryDeposit(UUID factionId, double amount) {
        if (!resolve() || factionId == null || amount <= 0) return false;
        try {
            Object faction = byIdMethod.invoke(manager, factionId);
            if (faction == null || !resolveTreasury(faction)) return false;
            if (!freshApplyTreasury(faction)) return false;
            Object treasury = fTreasury.invoke(faction);
            Object result = tDeposit.invoke(treasury, amount);
            boolean done = !(result instanceof Boolean b) || b;
            if (done) writeThroughTreasury(faction);
            return done;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.warning("ArgutusFactions treasury deposit failed: " + e.getMessage());
            return false;
        }
    }
}
