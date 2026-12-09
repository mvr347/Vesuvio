package net.lovelace.vesuvio.check.combat;

import net.lovelace.vesuvio.check.CheckResult;
import net.lovelace.vesuvio.data.DecayingEvidence;
import net.lovelace.vesuvio.data.UserData;
import net.lovelace.vesuvio.engine.AttackSnapshot;
import net.lovelace.vesuvio.engine.HitboxHistoryTracker;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * KillAura MoveDirection: compares where a sprinting attacker is actually travelling against
 * where their attack claims to be aimed - a different signal from {@code KillauraAngleCheck},
 * which only looks at the crosshair/look-direction angle.
 *
 * <h2>The signature</h2>
 * Vanilla sprint redirects a player's horizontal movement toward wherever their input keys point
 * relative to their current camera each tick - turning to face and attack a target naturally pulls
 * movement toward it too, or breaks the straight-line sprint. A silent-aim / LockView style
 * killaura instead computes the attack packet's required angle without genuinely changing input:
 * the player keeps running in their original direction, sprint uninterrupted, while attacking a
 * target well off to the side or behind them. A human sprinting forward physically cannot also be
 * landing clean hits on something behind them without that showing up as a change in where they
 * are actually going.
 *
 * Author: Lovelace
 */
public final class MoveDirectionCheck {

    /**
     * Minimum recent horizontal speed, in blocks/tick, before a movement direction is trusted at
     * all. A sprinting player blocked by geometry (wall, corner) has near-zero actual movement and
     * no meaningful direction to compare - well under vanilla sprint speed (~0.28b/t).
     */
    private static final double MIN_MOVE_SPEED = 0.15;

    /**
     * Angle beyond which the attack direction can no longer be explained as "mostly forward".
     * Generous: quick redirects during real PVP can momentarily produce a wide angle, so only
     * attacks clearly to the side or behind (comfortably past a right angle) count.
     */
    private static final double MAX_ANGLE_DEGREES = 100.0;

    // A randomized aura defeats a "3 in a row" counter for free by correcting its own direction
    // one hit out of several - see CLAUDE.md. DecayingEvidence instead: half-life short enough
    // that evidence from a fight several minutes ago is gone, but long enough that a real fight's
    // worth of hits accumulates within it.
    private static final double EVIDENCE_HALF_LIFE_MS = 15_000.0;
    private static final double EVIDENCE_CLEAN_RELIEF = 0.5;
    private static final double EVIDENCE_THRESHOLD = 3.0;
    private static final int EVIDENCE_MIN_EVENTS = 4;

    /**
     * Judged only from what the client reported AT the attack packet ({@link AttackSnapshot}): its own sprint flag, its
     * movement between the last two position packets and its eye position. This check runs a tick after the packet (the
     * combat check needs live entity lists), and by then the server's sprint flag can be cleared by the knockback of this very
     * hit and the live position can include later packets.
     */
    public CheckResult check(Player attacker, Entity target, UserData data, AttackSnapshot attack,
                             HitboxHistoryTracker hitboxTracker, double transactionRtt) {
        if (attacker == null || target == null || data == null || attack == null) return CheckResult.pass("MoveDirection");
        long nowNanos = System.nanoTime();
        DecayingEvidence evidence = data.getMoveDirectionEvidence();

        if (!attack.clientSprinting() || !attack.moveKnown() || data.hasRecentTeleport()) {
            return CheckResult.pass("MoveDirection");
        }

        // Knockback from a counter-hit, water and ice all push the player along a vector that has nothing to do with where
        // they are trying to go, so the movement direction says nothing about the attack direction there.
        var env = data.getEnvironment();
        if (data.hasRecentVelocity() || env.inWater() || env.inLava() || env.swimming() || isIce(env.blockBelow())) {
            return CheckResult.pass("MoveDirection");
        }

        double moveX = attack.moveDx();
        double moveZ = attack.moveDz();
        double moveSpeed = Math.hypot(moveX, moveZ);

        if (moveSpeed < MIN_MOVE_SPEED) {
            return CheckResult.pass("MoveDirection");
        }

        Location eye = attack.eyeLocation(attacker);
        double toTargetX;
        double toTargetZ;
        double toTargetLen;
        double bestAngle = Double.NaN;
        if (target instanceof Player targetPlayer) {
            // Where the attacker's client rendered the target: the candidates of the RTT window, the one closest to the
            // movement direction wins (a doubt is never evidence). No RTT or no history -> no verdict.
            if (hitboxTracker == null || transactionRtt < 0 || transactionRtt > 1000) return CheckResult.pass("MoveDirection");
            var candidates = hitboxTracker.attackCandidates(targetPlayer, (int) Math.round(transactionRtt), attack.receivedNanos());
            if (candidates.isEmpty()) return CheckResult.pass("MoveDirection");
            for (var box : candidates) {
                double dx = (box.minX() + box.maxX()) / 2.0 - eye.getX();
                double dz = (box.minZ() + box.maxZ()) / 2.0 - eye.getZ();
                if (Math.hypot(dx, dz) < 0.3) return CheckResult.pass("MoveDirection");
                double angle = angleBetween(moveX, moveZ, dx, dz);
                if (Double.isNaN(bestAngle) || angle < bestAngle) bestAngle = angle;
            }
            toTargetX = 0;
            toTargetZ = 0;
            toTargetLen = 1;
        } else {
            Location targetLoc = target.getLocation();
            toTargetX = targetLoc.getX() - eye.getX();
            toTargetZ = targetLoc.getZ() - eye.getZ();
            toTargetLen = Math.hypot(toTargetX, toTargetZ);
        }

        if (toTargetLen < 0.3) {
            // Right next to the target horizontally - direction is ambiguous, not evidence either way.
            return CheckResult.pass("MoveDirection");
        }

        double angleDegrees = Double.isNaN(bestAngle) ? angleBetween(moveX, moveZ, toTargetX, toTargetZ) : bestAngle;

        if (angleDegrees <= MAX_ANGLE_DEGREES) {
            evidence.relieve(EVIDENCE_CLEAN_RELIEF, nowNanos, EVIDENCE_HALF_LIFE_MS);
            return CheckResult.pass("MoveDirection");
        }

        double score = evidence.reward(1.0, nowNanos, EVIDENCE_HALF_LIFE_MS);
        if (score < EVIDENCE_THRESHOLD || evidence.events() < EVIDENCE_MIN_EVENTS) {
            return CheckResult.pass("MoveDirection");
        }

        evidence.reset();

        Map<String, Object> details = new HashMap<>();
        details.put("angle", angleDegrees);
        details.put("moveSpeed", moveSpeed);
        details.put("score", score);
        details.put("threshold", EVIDENCE_THRESHOLD);
        details.put("target", target.getName() != null ? target.getName() : target.getType().name());

        return CheckResult.flag("MoveDirection", 0.88, 3.5,
                String.format(Locale.US,
                        "Атака под углом %.1f° к направлению спринта без его прерывания (%.2f блока/такт, свидетельства %.1f/%.1f)",
                        angleDegrees, moveSpeed, score, EVIDENCE_THRESHOLD),
                details);
    }

    private static boolean isIce(org.bukkit.Material m) {
        return m == org.bukkit.Material.ICE || m == org.bukkit.Material.PACKED_ICE
                || m == org.bukkit.Material.BLUE_ICE || m == org.bukkit.Material.FROSTED_ICE;
    }

    /**
     * Angle, in degrees, between the horizontal movement vector (moveX, moveZ) and the horizontal
     * direction to the target (toTargetX, toTargetZ). Exposed as pure math so the geometry can be
     * unit tested without a live Bukkit {@link Player}/{@link Entity}.
     */
    public static double angleBetween(double moveX, double moveZ, double toTargetX, double toTargetZ) {
        double moveLen = Math.hypot(moveX, moveZ);
        double toTargetLen = Math.hypot(toTargetX, toTargetZ);
        if (moveLen == 0 || toTargetLen == 0) return 0.0;

        double dot = (moveX * toTargetX + moveZ * toTargetZ) / (moveLen * toTargetLen);
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return Math.toDegrees(Math.acos(dot));
    }
}
