package com.argutus.market.logic;

/**
 * Experience-point arithmetic for the XP market (§M12): the
 * vanilla level curve, as pure functions. A player's total
 * points derive from (level, progress-to-next-level); a sale
 * deducts points from the total and the level/progress pair is
 * re-derived — XP is spent from the whole pool, not level by
 * level.
 */
public final class XpMath {
    private XpMath() {}

    /** Total points required to REACH a level (the vanilla curve). */
    public static int totalForLevel(int level) {
        if (level <= 0) return 0;
        if (level <= 16) return level * level + 6 * level;
        if (level <= 31) return (int) (2.5 * level * level - 40.5 * level + 360);
        return (int) (4.5 * level * level - 162.5 * level + 2220);
    }

    /** Points from one level to the next. */
    public static int pointsToNext(int level) {
        return totalForLevel(level + 1) - totalForLevel(level);
    }

    /** A player's total points from their level and their progress (points into the current level). */
    public static int totalPoints(int level, int progressPoints) {
        return totalForLevel(level) + Math.max(0, progressPoints);
    }

    public record LevelProgress(int level, int pointsIntoLevel, int pointsToNext) {}

    /** Split a total point pool back into (level, progress) — the shape a deduction lands in. */
    public static LevelProgress fromTotal(int totalPoints) {
        int total = Math.max(0, totalPoints);
        int level = 0;
        while (totalForLevel(level + 1) <= total) level++;
        int into = total - totalForLevel(level);
        return new LevelProgress(level, into, pointsToNext(level));
    }
}
