package net.lovelace.vesuvio.engine;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Historical Hitbox & Latency Compensated Bounding Box Tracker (inspired by GrimAC).
 * Keeps a rolling history of up to 40 snapshots (about 2 seconds) of entity positions to rewind target hitboxes
 * accurately based on attacker latency, enabling false-positive-free Reach detection.
 *
 * Author: Lovelace
 */
public final class HitboxHistoryTracker {

    private static final int MAX_SNAPSHOTS = 40; // 2 seconds of tick history

    public record BoxSnapshot(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            long timestampNanos
    ) {
        public double distanceTo(double x, double y, double z) {
            double cx = Math.max(minX, Math.min(x, maxX));
            double cy = Math.max(minY, Math.min(y, maxY));
            double cz = Math.max(minZ, Math.min(z, maxZ));
            double dx = x - cx;
            double dy = y - cy;
            double dz = z - cz;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        /** Slab intersection of a normalized sight ray with the slightly expanded hitbox. */
        public double rayDistance(double x, double y, double z, double dx, double dy, double dz, double expand) {
            double near = 0, far = Double.POSITIVE_INFINITY;
            double[] origins = {x, y, z}, directions = {dx, dy, dz};
            double[] lower = {minX - expand, minY - expand, minZ - expand};
            double[] upper = {maxX + expand, maxY + expand, maxZ + expand};
            for (int axis = 0; axis < 3; axis++) {
                if (!Double.isFinite(origins[axis]) || !Double.isFinite(directions[axis])) return Double.POSITIVE_INFINITY;
                if (Math.abs(directions[axis]) < 1.0e-12) {
                    if (origins[axis] < lower[axis] || origins[axis] > upper[axis]) return Double.POSITIVE_INFINITY;
                } else {
                    double a = (lower[axis] - origins[axis]) / directions[axis];
                    double b = (upper[axis] - origins[axis]) / directions[axis];
                    near = Math.max(near, Math.min(a, b));
                    far = Math.min(far, Math.max(a, b));
                    if (near > far) return Double.POSITIVE_INFINITY;
                }
            }
            return near;
        }
    }

    private final Map<UUID, Deque<BoxSnapshot>> history = new ConcurrentHashMap<>();

    /**
     * Candidate frames near the client's rendered time, anchored to packet receipt rather than
     * scheduler execution. Test every candidate: a valid historical hit must not become a flag
     * merely because the nearest server tick differs from client interpolation.
     */
    public List<BoxSnapshot> attackCandidates(Player target, int pingMs, long receivedNanos) {
        return attackCandidates(target, pingMs, receivedNanos, 0.0);
    }

    /**
     * @param extraWindowMs widens the window on both sides: how much the real delay of this particular attack can exceed the
     *                      smoothed RTT (a spike of the last sample over the average, plus how long the oldest transaction
     *                      has been waiting for its answer)
     */
    public List<BoxSnapshot> attackCandidates(Player target, int pingMs, long receivedNanos, double extraWindowMs) {
        Deque<BoxSnapshot> queue = history.get(target.getUniqueId());
        if (queue == null) return List.of();
        long extra = (long) (Math.max(0.0, extraWindowMs) * 1_000_000.0);
        long rendered = receivedNanos - Math.max(0, pingMs) * 1_000_000L;
        List<BoxSnapshot> result = new ArrayList<>();
        synchronized (queue) {
            for (BoxSnapshot box : queue) {
                if (box.timestampNanos() >= rendered - 150_000_000L - extra
                        && box.timestampNanos() <= Math.min(receivedNanos, rendered + 50_000_000L + extra)) result.add(box);
            }
        }
        return result;
    }

    /**
     * Called every server tick to capture the current bounding boxes of all online players.
     */
    public void recordTick() {
        long now = System.nanoTime();
        for (Player p : Bukkit.getOnlinePlayers()) {
            BoundingBox bb = p.getBoundingBox();
            BoxSnapshot snap = new BoxSnapshot(
                    bb.getMinX(), bb.getMinY(), bb.getMinZ(),
                    bb.getMaxX(), bb.getMaxY(), bb.getMaxZ(),
                    now
            );

            Deque<BoxSnapshot> queue = history.computeIfAbsent(p.getUniqueId(), id -> new ArrayDeque<>(MAX_SNAPSHOTS));
            synchronized (queue) {
                if (queue.size() >= MAX_SNAPSHOTS) {
                    queue.pollFirst();
                }
                queue.addLast(snap);
            }
        }
    }

    /**
     * Returns the target's bounding box rewound to the moment seen on attacker's screen.
     */
    public BoxSnapshot getRewoundBox(Player target, int attackerPingMs) {
        Deque<BoxSnapshot> queue = history.get(target.getUniqueId());
        if (queue == null) {
            BoundingBox bb = target.getBoundingBox();
            return new BoxSnapshot(bb.getMinX(), bb.getMinY(), bb.getMinZ(), bb.getMaxX(), bb.getMaxY(), bb.getMaxZ(), System.nanoTime());
        }

        long targetTimeNanos = System.nanoTime() - (attackerPingMs * 1_000_000L);
        BoxSnapshot best = null;
        long minDiff = Long.MAX_VALUE;

        synchronized (queue) {
            for (BoxSnapshot snap : queue) {
                long diff = Math.abs(snap.timestampNanos() - targetTimeNanos);
                if (diff < minDiff) {
                    minDiff = diff;
                    best = snap;
                }
            }
        }

        if (best == null) {
            BoundingBox bb = target.getBoundingBox();
            return new BoxSnapshot(bb.getMinX(), bb.getMinY(), bb.getMinZ(), bb.getMaxX(), bb.getMaxY(), bb.getMaxZ(), System.nanoTime());
        }

        return best;
    }

    /**
     * Searches the full history for the newest snapshot age that would place the target within
     * {@code maxReach} of {@code eyeX/Y/Z}, returning {@code -1} if no snapshot in the tracked
     * window (up to {@link #MAX_SNAPSHOTS} ticks) makes the hit valid at all.
     *
     * <p>Used by {@code check.combat.BackTrackCheck} to find how far back in time a hit actually
     * needed to reach, independent of any latency the attacker claims - unlike
     * {@link #getRewoundBox}, which looks up a single snapshot at a caller-supplied age, this
     * answers "what age would this hit require" so it can be compared against the attacker's real
     * measured round-trip rather than trusted latency they report.
     */
    public double findRequiredRewindMs(Player target, double eyeX, double eyeY, double eyeZ, double maxReach) {
        return findRequiredRewindMs(target, eyeX, eyeY, eyeZ, maxReach, System.nanoTime());
    }

    /** Same, with the age measured from {@code nowNanos} (the moment the attack packet arrived) instead of from this call. */
    public double findRequiredRewindMs(Player target, double eyeX, double eyeY, double eyeZ, double maxReach, long nowNanos) {
        Deque<BoxSnapshot> queue = history.get(target.getUniqueId());
        if (queue == null) return -1;

        synchronized (queue) {
            return minimumRequiredRewindMs(queue, eyeX, eyeY, eyeZ, maxReach, nowNanos);
        }
    }

    public static double minimumRequiredRewindMs(Iterable<BoxSnapshot> frames, double x, double y, double z,
                                                 double reach, long now) {
        double newestValidMs = -1;
        for (BoxSnapshot snap : frames) {
            if (snap.timestampNanos() <= now && snap.distanceTo(x, y, z) <= reach) {
                double ageMs = (now - snap.timestampNanos()) / 1_000_000.0;
                if (newestValidMs < 0 || ageMs < newestValidMs) newestValidMs = ageMs;
            }
        }
        return newestValidMs;
    }

    public void remove(UUID uuid) {
        history.remove(uuid);
    }

    public void retainOnline(Set<UUID> online) {
        history.keySet().retainAll(online);
    }
}
