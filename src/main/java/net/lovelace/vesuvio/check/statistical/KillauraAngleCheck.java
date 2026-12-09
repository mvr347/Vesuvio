package net.lovelace.vesuvio.check.statistical;

import net.lovelace.vesuvio.check.CheckResult;
import net.lovelace.vesuvio.config.ConfigManager;
import net.lovelace.vesuvio.data.DecayingEvidence;
import net.lovelace.vesuvio.data.UserData;
import net.lovelace.vesuvio.engine.EnvironmentSnapshotService;
import net.lovelace.vesuvio.engine.HitboxHistoryTracker;
import net.lovelace.vesuvio.engine.TransactionManager;
import net.lovelace.vesuvio.feature.AimFeatureExtractor;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Advanced Combat: Field-of-View (FOV), Line-of-Sight, and Crosshair Ray Analyzer.
 * Inspired by GrimAC, Reflex, and Vulcan.
 *
 * Catches:
 * 1. WallHit: Attacking entities through solid blocks/obstacles.
 * 2. SilentAim: Attack packet sent while player crosshair ray completely misses entity hitbox,
 *    rewound to the moment the attacker's client actually saw it.
 * 3. KillauraAngle: Attacking entities outside human field of view (multi-point sampled).
 * 4. PerfectAimLock / StaticAimTracking / AimConsistency: accumulator-based aim-quality signatures.
 * 5. ReactionTime: attack landing implausibly soon after the attacker last turned meaningfully.
 * 6. TargetSwitch: switching attack target without a corresponding look-delta.
 *
 * Sub-checks 4-6 accumulate decaying evidence ({@link DecayingEvidence}) rather than counting
 * consecutive hits: a randomized aura defeats any "N in a row" counter for free by behaving humanly
 * one hit out of five, while an accumulator only cares about the ratio of suspicious to clean hits
 * inside a decay window. Each sub-check's configured {@code streak} value is reused as the score
 * threshold, so previously tuned numbers keep their meaning (one suspicious hit is still worth 1.0).
 *
 * All angle/streak/tolerance thresholds are configurable (see ConfigManager) and, where noted,
 * scaled by the player's dynamic Trust/Risk sensitivity multiplier so a proven-clean player is not
 * judged as harshly as a fresh or already-suspect one.
 *
 * Author: Lovelace
 */
public final class KillauraAngleCheck {

    private static final Logger LOGGER = Logger.getLogger("Vesuvio");

    private final ConfigManager config;
    private final HitboxHistoryTracker hitboxTracker;
    private final TransactionManager transactionManager;

    public KillauraAngleCheck(ConfigManager config, HitboxHistoryTracker hitboxTracker, TransactionManager transactionManager) {
        this.config = config;
        this.hitboxTracker = hitboxTracker;
        this.transactionManager = transactionManager;
    }

    public CheckResult check(Player attacker, Entity target, UserData data) {
        return check(attacker, target, data, null);
    }

    public CheckResult check(Player attacker, Entity target, UserData data,
                             net.lovelace.vesuvio.engine.AttackSnapshot attack) {
        if (attacker == null || target == null || data == null) return CheckResult.pass("KillauraAngle");

        double sensitivity = (config != null && config.isKillauraDynamicSensitivityEnabled())
                ? data.getSensitivityMultiplier() : 1.0;

        // Each attack carries its own immutable position/rotation through both scheduler hops.
        UserData.PendingRotation pending = attack == null ? data.consumePendingAttackRotation()
                : new UserData.PendingRotation(attack.rotationKnown(), attack.yaw(), attack.pitch());
        Location eyeLoc = attack == null ? attacker.getEyeLocation() : attack.eyeLocation(attacker);
        float currentYaw = pending.present() ? pending.yaw() : eyeLoc.getYaw();
        float currentPitch = pending.present() ? pending.pitch() : eyeLoc.getPitch();
        Location judgedLoc = eyeLoc.clone();
        judgedLoc.setYaw(currentYaw);
        judgedLoc.setPitch(currentPitch);

        BoundingBox liveBox = target.getBoundingBox();
        double rtt = transactionManager == null ? -1 : transactionManager.getTransactionPing(attacker.getUniqueId());

        if (!(target instanceof Player)) {
            // Only players have a hitbox history. Vehicles, projectiles and anything carrying a passenger have a hitbox that
            // moves in ways the server box does not describe: geometry is not judged for them at all.
            if (target instanceof org.bukkit.entity.Vehicle || target instanceof org.bukkit.entity.Projectile
                    || !target.getPassengers().isEmpty()) {
                return CheckResult.pass("KillauraAngle");
            }
            // Every other non-player is judged against its live box widened by how far it can have travelled while the
            // attacker's screen lagged behind: |velocity| per tick times the lag in ticks.
            double lagTicks = Math.min(12.0, (rtt < 0 ? 100.0 : rtt) / 50.0 + 2.0);
            double travel = Math.min(2.0, target.getVelocity().length() * lagTicks);
            if (travel > 0.0) liveBox = liveBox.clone().expand(travel);
        }

        Vector toCenter = liveBox.getCenter().subtract(eyeLoc.toVector());
        double distSq = toCenter.lengthSquared();
        if (distSq < 0.25) {
            // Right inside target body, angle is ambiguous
            return CheckResult.pass("KillauraAngle");
        }

        double distance = Math.sqrt(distSq);
        Vector eyeDir = judgedLoc.getDirection().normalize();

        // -------------------------------------------------------------
        // 1. Multi-point angle sampling: the naive "angle to hitbox center" flags a perfectly
        // legitimate hit on a target's edge (crouched, prone in a doorway, strafing at melee
        // range) as if it missed entirely. Sampling center/head/feet/nearest-box-point and taking
        // the smallest angle across them is what GrimAC-class anticheats do for the same reason -
        // a cheat that is actually aiming somewhere else entirely still fails every sample point.
        // -------------------------------------------------------------
        double effectiveAngle = minAngleToBox(eyeLoc, eyeDir, liveBox);
        long received = attack == null ? System.nanoTime() : attack.receivedNanos();
        if (data.hasRecentTeleport() || System.nanoTime() - received > 500_000_000L) return CheckResult.pass("KillauraAngle");
        java.util.List<HitboxHistoryTracker.BoxSnapshot> candidates = java.util.List.of();
        if (target instanceof Player p && hitboxTracker != null) {
            if (rtt < 0 || rtt > 1000) return CheckResult.pass("KillauraAngle");
            candidates = hitboxTracker.attackCandidates(p, (int) Math.round(rtt), received);
            if (candidates.isEmpty()) return CheckResult.pass("KillauraAngle");
            for (var box : candidates) {
                effectiveAngle = Math.min(effectiveAngle, minAngleToBox(eyeLoc, eyeDir,
                        new BoundingBox(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())));
            }
        }
        // The first rotation within 150 ms AFTER the attack packet belongs to the same client tick (the client sends the attack
        // first): take the smaller error of the two, so a sharp correction right after the click is not read as a miss.
        java.util.List<Vector> aimDirs = new java.util.ArrayList<>(2);
        aimDirs.add(eyeDir);
        if (attack != null) {
            UserData.PendingRotation later = data.firstRotationAfter(received, 150_000_000L);
            if (later.present()) {
                Location laterLoc = eyeLoc.clone();
                laterLoc.setYaw(later.yaw());
                laterLoc.setPitch(later.pitch());
                Vector laterDir = laterLoc.getDirection().normalize();
                aimDirs.add(laterDir);
                effectiveAngle = Math.min(effectiveAngle, minAngleToBox(eyeLoc, laterDir, liveBox));
                for (var box : candidates) {
                    effectiveAngle = Math.min(effectiveAngle, minAngleToBox(eyeLoc, laterDir,
                            new BoundingBox(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())));
                }
            }
        }
        double angleDegrees = angleTo(eyeDir, toCenter.clone().normalize());

        double fovLimit = scaleThresholdUp(config != null ? config.getKillauraFovLimitDegrees() : 75.0, sensitivity);

        // With settings.debug on, print the geometry of EVERY attack, not just the ones that flag.
        // A report of "the anticheat did not catch this" is otherwise impossible to act on: the
        // difference between a cheat the checks genuinely miss and one they correctly see as
        // aiming at its target (a module that snaps the rotation for the attack and restores it,
        // so the victim sees a back turned but the server never does) is a single number, and it
        // is a number only the server can read.
        if (config != null && config.isDebug()) {
            LOGGER.info(String.format(Locale.US,
                    "[Атака] %s -> %s | угол=%.1f угол_к_центру=%.1f предел_обзора=%.1f "
                            + "(база %.1f / чувствительность %.2f) расстояние=%.2f поворот=%.1f наклон=%.1f "
                            + "источник_поворота=%s (текущий_поворот=%.1f текущий_наклон=%.1f)",
                    attacker.getName(),
                    target.getName() != null ? target.getName() : target.getType().name(),
                    effectiveAngle, angleDegrees, fovLimit,
                    config.getKillauraFovLimitDegrees(), sensitivity, distance,
                    currentYaw, currentPitch,
                    pending.present() ? "пакет атаки" : "текущая позиция",
                    eyeLoc.getYaw(), eyeLoc.getPitch()));
        }

        // -------------------------------------------------------------
        // 2. Line-of-Sight / WallHit Check (GrimAC / Vulcan technique)
        // -------------------------------------------------------------
        double wallhitTolerance = config != null ? config.getKillauraWallhitTolerance() : 0.35;
        var liveIntersection = liveBox.clone().expand(0.03).rayTrace(eyeLoc.toVector(), eyeDir, 6.0);
        double sightDistance = liveIntersection == null ? Double.POSITIVE_INFINITY
                : liveIntersection.getHitPosition().distance(eyeLoc.toVector());
        for (var candidate : candidates) {
            sightDistance = Math.min(sightDistance, candidate.rayDistance(eyeLoc.getX(), eyeLoc.getY(), eyeLoc.getZ(),
                    eyeDir.getX(), eyeDir.getY(), eyeDir.getZ(), 0.03));
        }
        if (Double.isFinite(sightDistance) && sightDistance > 0.8) {
            // Trace to the actual attack ray/box intersection. A blocked centre point does
            // not imply the target's visible shoulder is blocked.
            RayTraceResult blockHit = attacker.getWorld().rayTraceBlocks(
                    eyeLoc, eyeDir, sightDistance, FluidCollisionMode.NEVER, true
            );
            if (blockHit != null && blockHit.getHitBlock() != null) {
                Block b = blockHit.getHitBlock();
                // Dropped the isOccluding() requirement: a fence, wall, iron bars or glass pane is
                // not "occluding" (light still passes) but very much blocks a melee hit, and
                // rayTraceBlocks(ignorePassableBlocks=true) already resolves against the block's
                // real collision shape - so any non-null hit here already accounts for slabs,
                // stairs, and other partial blocks correctly. isOccluding() only excluded exactly
                // the solid-but-non-occluding case a real attacker also cannot swing through.
                //
                // Mangrove roots (and its muddy variant) are the one material where isPassable()
                // itself is misleading rather than merely incomplete - see
                // EnvironmentSnapshotService#isGenuinelySolid for the concrete Phase/GhostHand false
                // positive this same mismatch produced against a player simply chopping a mangrove
                // tree. Combat through the same root clutter would misfire on the identical mismatch.
                if (EnvironmentSnapshotService.blocksMeleeRay(b)) {
                    double distToBlock = blockHit.getHitPosition().distance(eyeLoc.toVector());
                    if (distToBlock < sightDistance - wallhitTolerance) {
                        // The ray along the aim line is blocked, but that is only a wall hit when NO point of ANY candidate
                        // hitbox can be seen: a player's shoulder visible past a corner is a legal hit.
                        java.util.List<BoundingBox> allBoxes = new java.util.ArrayList<>();
                        allBoxes.add(liveBox);
                        for (var cb : candidates) {
                            allBoxes.add(new BoundingBox(cb.minX(), cb.minY(), cb.minZ(), cb.maxX(), cb.maxY(), cb.maxZ()));
                        }
                        if (anyPointVisible(attacker.getWorld(), eyeLoc, allBoxes)) {
                            data.getWallHitEvidence().relieve(0.5, received, 10_000);
                        } else {
                            double wallScore = data.getWallHitEvidence().reward(1.0, received, 10_000);
                            if (wallScore >= 1.45 && data.getWallHitEvidence().events() >= 2) {
                                data.getWallHitEvidence().reset();
                                Map<String, Object> details = new HashMap<>();
                                details.put("block", b.getType().name());
                                details.put("distToBlock", distToBlock);
                                details.put("distToTarget", distance);

                                String explanation = String.format(Locale.US,
                                        "Атака сквозь сплошное препятствие %s (блок: %.2f м, цель: %.2f м)",
                                        b.getType().name(), distToBlock, distance);

                                return CheckResult.flag("WallHit", 0.98, 3.5, explanation, details);
                            }
                        }
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // 3. Crosshair Ray AABB Intersection (Silent Aim detection), rewound to the hitbox the
        // attacker's own client actually rendered (latency-compensated) rather than the live
        // server-side box - the same rewind logic Reach/BackTrack use, so a legitimate hit on a
        // moving target under real ping is never judged against where it already moved to.
        // -------------------------------------------------------------
        double transactionRtt = transactionManager != null ? transactionManager.getTransactionPing(attacker.getUniqueId()) : -1;
        double pingThreshold = config != null ? config.getKillauraPingBufferThresholdMs() : 120.0;
        // Player#getPing() is spoofable and a high value buys a wider hitbox buffer, so it is never used here. Without a
        // transaction RTT (only reachable for non-player targets) the wider buffer applies: an unknown latency is not evidence.
        int effectivePing = transactionRtt >= 0 ? (int) Math.round(transactionRtt) : (int) Math.ceil(pingThreshold) + 1;
        double pingBufferHigh = config != null ? config.getKillauraPingBufferHigh() : 0.20;
        double pingBufferLow = config != null ? config.getKillauraPingBufferLow() : 0.08;
        double pingBuffer = (effectivePing > pingThreshold) ? pingBufferHigh : pingBufferLow;
        double hitboxExpand = config != null ? config.getKillauraHitboxExpand() : 0.28;

        BoundingBox rewoundBox = liveBox;
        if (hitboxTracker != null && target instanceof Player targetPlayer) {
            HitboxHistoryTracker.BoxSnapshot snap = hitboxTracker.getRewoundBox(targetPlayer, effectivePing);
            rewoundBox = new BoundingBox(snap.minX(), snap.minY(), snap.minZ(), snap.maxX(), snap.maxY(), snap.maxZ());
        }
        BoundingBox targetBox = rewoundBox.clone().expand(hitboxExpand + pingBuffer);
        RayTraceResult crosshairHit = null;
        for (Vector dir : aimDirs) {
            crosshairHit = targetBox.rayTrace(eyeLoc.toVector(), dir, 6.0);
            if (crosshairHit == null) {
                for (var box : candidates) {
                    BoundingBox candidate = new BoundingBox(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())
                            .expand(hitboxExpand + pingBuffer);
                    RayTraceResult hit = candidate.rayTrace(eyeLoc.toVector(), dir, 6.0);
                    if (hit != null) { crosshairHit = hit; break; }
                }
            }
            if (crosshairHit != null) break;
        }
        // "Gaze on target": the line of sight really passes through the (barely widened) hitbox of the target being hit. Evidence
        // of a target switch or static tracking only counts when it does not: a target that drifted 4 degrees while the camera
        // stayed put and the hit still landed inside the box is ordinary play.
        boolean gazeOnTarget = false;
        for (Vector dir : aimDirs) {
            if (liveBox.clone().expand(0.1).rayTrace(eyeLoc.toVector(), dir, 6.0) != null
                    || rewoundBox.clone().expand(0.1).rayTrace(eyeLoc.toVector(), dir, 6.0) != null) {
                gazeOnTarget = true;
                break;
            }
            for (var box : candidates) {
                if (new BoundingBox(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())
                        .expand(0.1).rayTrace(eyeLoc.toVector(), dir, 6.0) != null) {
                    gazeOnTarget = true;
                    break;
                }
            }
            if (gazeOnTarget) break;
        }
        if (crosshairHit == null && rtt >= 0 && rtt < 500) {
            double score = data.hitboxEvidence().reward(1, received, 3000);
            if (score >= 4 && data.hitboxEvidence().events() >= 4) {
                data.hitboxEvidence().reset();
                return CheckResult.flag("Hitbox", 0.92, 2.5,
                        "Повторные атаки мимо всех хитбоксов с учётом задержки",
                        Map.of("angle", effectiveAngle, "ping", rtt, "candidates", candidates.size()));
            }
        } else {
            data.hitboxEvidence().relieve(0.25, received, 3000);
        }

        double silentAimAngle = scaleThresholdUp(config != null ? config.getKillauraSilentAimAngleDegrees() : 45.0, sensitivity);
        if (crosshairHit != null || effectiveAngle <= silentAimAngle) {
            data.getSilentAimEvidence().relieve(0.25, received, 10_000);
        }
        if (crosshairHit == null && effectiveAngle > silentAimAngle
                && accumulates(data.getSilentAimEvidence(), received)) {
            Map<String, Object> details = new HashMap<>();
            details.put("angle", effectiveAngle);
            details.put("target", target.getName() != null ? target.getName() : target.getType().name());
            details.put("ping", effectivePing);
            details.put("transactionRttMs", transactionRtt);

            String explanation = String.format(Locale.US,
                    "Прицел полностью вне хитбокса цели с учётом задержки (угол: %.1f°, пинг: %d мс)",
                    effectiveAngle, effectivePing);

            return CheckResult.flag("SilentAim", 0.94, 2.5, explanation, details);
        }

        // -------------------------------------------------------------
        // 4. Absolute Peripheral FOV Limit (360 Killaura), on the multi-point effective angle so a
        // legitimate edge-of-hitbox hit is judged fairly.
        // -------------------------------------------------------------
        if (effectiveAngle <= fovLimit) {
            data.getFovEvidence().relieve(0.25, received, 10_000);
        }
        if (effectiveAngle > fovLimit && accumulates(data.getFovEvidence(), received)) {
            Map<String, Object> details = new HashMap<>();
            details.put("angle", effectiveAngle);
            details.put("centerAngle", angleDegrees);
            details.put("target", target.getName() != null ? target.getName() : target.getType().name());
            details.put("fovLimit", fovLimit);

            String explanation = String.format(Locale.US,
                    "Атака вне поля зрения (угол: %.1f°, максимум: %.1f°)", effectiveAngle, fovLimit);

            data.resetPerfectAimStreak();
            data.resetAimConsistencyStreak();
            return CheckResult.flag("KillauraAngle", 0.96, 3.0, explanation, details);
        }

        long nowNanos = System.nanoTime();
        // currentYaw/currentPitch were already resolved above (attack-time rotation when
        // available) - reused here rather than re-reading attacker.getLocation(), which by this
        // point in the method may already reflect a LATER rotation packet than the one this
        // attack was actually sent with.
        float requiredYaw = requiredYaw(toCenter.getX(), toCenter.getZ());
        float requiredPitch = requiredPitch(toCenter.getX(), toCenter.getY(), toCenter.getZ());

        // -------------------------------------------------------------
        // 5. Multi-target switch analysis: attacking a DIFFERENT entity than the previous attack,
        // shortly after it, with barely any change in the attacker's own look direction despite the
        // two targets requiring meaningfully different aim - the signature of an aura that snaps
        // its internal target reference without generating the mouse input a human retargeting
        // would need.
        // -------------------------------------------------------------
        CheckResult switchResult = checkTargetSwitch(data, target, currentYaw, currentPitch, requiredYaw, requiredPitch, nowNanos, gazeOnTarget);
        if (switchResult != null) {
            data.setLastAttackTarget(target.getEntityId(), nowNanos);
            data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
            return switchResult;
        }

        // -------------------------------------------------------------
        // 6. Reaction-time check: the attack lands implausibly soon after the attacker's camera
        // last made a meaningful turn - either no visible acquisition turn at all, or one so close
        // to the click that no human decision time separates them. Gated on a real angular
        // requirement existing (the target isn't already dead-center) so a player who was already
        // looking at the target is never penalised for reacting "instantly".
        // -------------------------------------------------------------
        CheckResult reactionResult = config != null && config.isKillauraReactionEnabled()
                ? checkReactionTime(data, effectiveAngle, received) : null;
        if (reactionResult != null) {
            data.setLastAttackTarget(target.getEntityId(), nowNanos);
            data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
            return reactionResult;
        }

        // -------------------------------------------------------------
        // 7. Perfect-Aim Streak: many consecutive hits landing dead-center on the hitbox
        // (sub-degree crosshair error) is not humanly sustainable across a real fight -
        // catches basic/free KillAura variants that snap-lock exactly onto the target's
        // center every single tick instead of the natural jitter of manual tracking.
        // -------------------------------------------------------------
        // Evidence from tight aim only counts when the aim line the target demands actually changed between two hits (1 degree):
        // a mob farm with a fixed crosshair and a target standing still is tight by construction, not by software.
        boolean requiredAngleMoved = data.hasLastAttackSnapshot()
                && angularDiff(data.getLastAttackRequiredYaw(), requiredYaw)
                + angularDiff(data.getLastAttackRequiredPitch(), requiredPitch) >= 1.0;
        double perfectAimAngle = config != null ? config.getKillauraPerfectAimAngleDegrees() : 0.6;
        double perfectAimThreshold = config != null ? config.getKillauraPerfectAimStreak() : 6;
        DecayingEvidence perfectAimEvidence = data.getPerfectAimEvidence();
        if (effectiveAngle < perfectAimAngle) {
            double score = requiredAngleMoved ? perfectAimEvidence.reward(1.0, nowNanos, evidenceHalfLifeMs())
                    : perfectAimEvidence.current(nowNanos, evidenceHalfLifeMs());
            if (requiredAngleMoved && score >= perfectAimThreshold && perfectAimEvidence.events() >= evidenceMinEvents()) {
                Map<String, Object> details = new HashMap<>();
                details.put("angle", effectiveAngle);
                details.put("score", score);
                details.put("threshold", perfectAimThreshold);
                details.put("hitsEvaluated", perfectAimEvidence.events());
                details.put("target", target.getName() != null ? target.getName() : target.getType().name());

                String explanation = String.format(Locale.US,
                        "Неестественная точность удержания прицела: %.1f свидетельств за %d ударов (порог %.1f, угол: %.3f°)",
                        score, perfectAimEvidence.events(), perfectAimThreshold, effectiveAngle);

                perfectAimEvidence.reset();
                data.setLastAttackTarget(target.getEntityId(), nowNanos);
                data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
                return CheckResult.flag("PerfectAimLock", confidenceFor(0.89, score, perfectAimThreshold), 2.0, explanation, details);
            }
        } else {
            perfectAimEvidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
        }

        // -------------------------------------------------------------
        // 8. Aim Consistency layer: compares the required-aim error against the natural jitter the
        // SAME player's own AimRingBuffer shows during ordinary look movement. A human's error
        // never sits meaningfully below their own demonstrated hand jitter for long - a killaura
        // that recalculates a slightly-humanized offset each tick still tends to average tighter
        // than the player's real mouse noise floor across many hits. Distinct from PerfectAimLock
        // (fixed absolute angle) in that the bar is calibrated per-player.
        // -------------------------------------------------------------
        CheckResult consistencyResult = requiredAngleMoved ? checkAimConsistency(data, effectiveAngle, target, nowNanos) : null;
        if (consistencyResult != null) {
            data.setLastAttackTarget(target.getEntityId(), nowNanos);
            data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
            return consistencyResult;
        }

        // -------------------------------------------------------------
        // 8b. Tracking Lag: everything above this line is defeated by a well-humanized continuous
        // killaura - jitter/random-offset passes GCD and PerfectAimLock, and the angle at the exact
        // attack tick is genuinely correct so FOV/SilentAim never trip. But over a WINDOW of many
        // ticks (not one attack) two things stay true regardless of humanization: a human's aiming
        // error grows when the target's required angle moves faster (they physically lag behind a
        // fast manoeuvre), and a human's error sits off-centre by a small, personal bias rather than
        // averaging to zero. A recalculated angle keeps the error flat no matter how fast the target
        // moves, and centres on zero because there is no hand behind it to bias one way. See
        // AimFeatureExtractor features 11 (speed/error correlation) and 14 (signed mean error).
        // -------------------------------------------------------------
        CheckResult trackingLagResult = checkTrackingLag(data, nowNanos);
        if (trackingLagResult != null) {
            data.setLastAttackTarget(target.getEntityId(), nowNanos);
            data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
            return trackingLagResult;
        }

        // -------------------------------------------------------------
        // 9. Hit-Rotation Consistency ("StaticAimTracking"): a real-world gap discovered while
        // testing a killaura that never had to turn at all, because both players stood still -
        // none of the rotation-delta checks above (or GCDAim/StatisticalAim) can see anything
        // wrong there, since a genuinely stationary target legitimately needs zero rotation.
        // This check instead asks: across two consecutive attacks, did the aim direction the
        // target ACTUALLY required change meaningfully (i.e. the target moved relative to the
        // attacker), while the attacker's OWN look yaw/pitch stayed essentially frozen, and they
        // still landed a clean hit? A human tracking a moving target with a truly unmoving
        // camera can't keep hitting it - that combination is the signature of aim/target
        // assistance that recalculates the correct angle without generating the mouse input a
        // real player tracking movement would produce. Mirrors the "hit-rotation check" technique
        // used by GrimAC/Vulcan-class anticheats.
        // -------------------------------------------------------------
        double staticTargetDelta = config != null ? config.getKillauraStaticTrackingTargetDeltaDegrees() : 4.0;
        double staticPlayerDelta = config != null ? config.getKillauraStaticTrackingPlayerDeltaDegrees() : 0.5;
        double staticMaxAngle = config != null ? config.getKillauraStaticTrackingMaxAngleDegrees() : 10.0;
        double staticThreshold = config != null ? config.getKillauraStaticTrackingStreak() : 3;

        if (data.hasLastAttackSnapshot()) {
            double targetAngularDelta = angularDiff(data.getLastAttackRequiredYaw(), requiredYaw)
                    + angularDiff(data.getLastAttackRequiredPitch(), requiredPitch);
            double playerAngularDelta = angularDiff(data.getLastAttackYaw(), currentYaw)
                    + angularDiff(data.getLastAttackPitch(), currentPitch);
            DecayingEvidence staticEvidence = data.getStaticTrackingEvidence();

            if (targetAngularDelta > staticTargetDelta && playerAngularDelta < staticPlayerDelta && effectiveAngle < staticMaxAngle
                    && !gazeOnTarget) {
                double score = staticEvidence.reward(1.0, nowNanos, evidenceHalfLifeMs());
                if (score >= staticThreshold && staticEvidence.events() >= evidenceMinEvents()) {
                    Map<String, Object> details = new HashMap<>();
                    details.put("targetAngularDelta", targetAngularDelta);
                    details.put("playerAngularDelta", playerAngularDelta);
                    details.put("angle", effectiveAngle);
                    details.put("score", score);
                    details.put("threshold", staticThreshold);
                    details.put("hitsEvaluated", staticEvidence.events());

                    String explanation = String.format(Locale.US,
                            "Слежение за движущейся целью (Δ%.1f°) без поворота камеры (Δ%.2f°) с попаданиями (угол: %.1f°, свидетельства %.1f/%.1f)",
                            targetAngularDelta, playerAngularDelta, effectiveAngle, score, staticThreshold);

                    staticEvidence.reset();
                    data.setLastAttackTarget(target.getEntityId(), nowNanos);
                    data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);
                    return CheckResult.flag("StaticAimTracking", confidenceFor(0.90, score, staticThreshold), 2.3, explanation, details);
                }
            } else {
                staticEvidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
            }
        }
        data.setLastAttackTarget(target.getEntityId(), nowNanos);
        data.setLastAttackSnapshot(currentYaw, currentPitch, requiredYaw, requiredPitch);

        return CheckResult.pass("KillauraAngle");
    }

    /**
     * Compares the aim error the target switch produced against the attacker's own look-delta.
     * Returns {@code null} when there is nothing to judge (no previous attack, same target, or
     * outside the switch window) rather than a passing {@link CheckResult}, so the caller can tell
     * "not applicable" apart from "evaluated and clean".
     */
    private CheckResult checkTargetSwitch(UserData data, Entity target, float currentYaw, float currentPitch,
                                           float requiredYaw, float requiredPitch, long nowNanos, boolean gazeOnTarget) {
        if (config == null || !data.hasLastAttackSnapshot()) return null;
        int lastTargetId = data.getLastAttackTargetId();
        if (lastTargetId < 0 || lastTargetId == target.getEntityId()) return null;

        double windowMs = config.getKillauraTargetSwitchWindowMs();
        double sinceLastAttackMs = (nowNanos - data.getLastAttackNanos()) / 1_000_000.0;
        if (sinceLastAttackMs > windowMs) return null;

        double requiredDelta = angularDiff(data.getLastAttackRequiredYaw(), requiredYaw)
                + angularDiff(data.getLastAttackRequiredPitch(), requiredPitch);
        double lookDelta = angularDiff(data.getLastAttackYaw(), currentYaw)
                + angularDiff(data.getLastAttackPitch(), currentPitch);

        double minRequiredDelta = config.getKillauraTargetSwitchMinRequiredDeltaDegrees();
        double maxLookDelta = config.getKillauraTargetSwitchMaxLookDeltaDegrees();

        DecayingEvidence evidence = data.getTargetSwitchEvidence();
        if (requiredDelta > minRequiredDelta && lookDelta < maxLookDelta && !gazeOnTarget) {
            double threshold = config.getKillauraTargetSwitchStreak();
            double score = evidence.reward(1.0, nowNanos, evidenceHalfLifeMs());
            if (score >= threshold && evidence.events() >= evidenceMinEvents()) {
                Map<String, Object> details = new HashMap<>();
                details.put("requiredDelta", requiredDelta);
                details.put("lookDelta", lookDelta);
                details.put("score", score);
                details.put("threshold", threshold);
                details.put("switchesEvaluated", evidence.events());
                details.put("sinceLastAttackMs", sinceLastAttackMs);

                String explanation = String.format(Locale.US,
                        "Смена цели атаки (нужен поворот Δ%.1f°) почти без движения камеры (Δ%.2f°) за %.0f мс, свидетельства %.1f/%.1f",
                        requiredDelta, lookDelta, sinceLastAttackMs, score, threshold);

                evidence.reset();
                return CheckResult.flag("TargetSwitch", confidenceFor(0.91, score, threshold), 2.4, explanation, details);
            }
        } else {
            evidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
        }
        return null;
    }

    /**
     * Compares the time since the attacker's camera last made a "real" turn against the attack
     * timestamp. Only evaluated when the target actually required a meaningful turn to acquire
     * (via {@code effectiveAngle} being past a small floor) so a player already looking at the
     * target is never penalised for a fast, honest click.
     */
    private CheckResult checkReactionTime(UserData data, double effectiveAngle, long nowNanos) {
        if (config == null) return null;
        double significantFloor = config.getKillauraReactionSignificantRotationDegrees();
        // nowNanos is the moment the ATTACK PACKET arrived, and only rotations received before it count: the check itself runs
        // later on the main thread, where "now" is always at least a tick past the click.
        long lastTurn = data.lastSignificantRotationBefore(nowNanos, significantFloor);
        if (effectiveAngle < significantFloor || lastTurn == 0L) return null;

        double reactionMs = (nowNanos - lastTurn) / 1_000_000.0;
        double minReactionMs = config.getKillauraReactionMinMs();

        // Negative/absurd values mean the "last significant rotation" timestamp predates this
        // combat encounter entirely (stale from a much earlier fight) - not evidence of anything.
        if (reactionMs < 0 || reactionMs > 5000.0) return null;

        DecayingEvidence evidence = data.getReactionTimeEvidence();
        if (reactionMs < minReactionMs) {
            double threshold = config.getKillauraReactionStreak();
            double score = evidence.reward(1.0, nowNanos, evidenceHalfLifeMs());
            if (score >= threshold && evidence.events() >= evidenceMinEvents()) {
                Map<String, Object> details = new HashMap<>();
                details.put("reactionMs", reactionMs);
                details.put("angle", effectiveAngle);
                details.put("score", score);
                details.put("threshold", threshold);
                details.put("attacksEvaluated", evidence.events());

                String explanation = String.format(Locale.US,
                        "Атака через %.0f мс после последнего заметного поворота (минимум человека около %.0f мс), свидетельства %.1f/%.1f за %d атак",
                        reactionMs, minReactionMs, score, threshold, evidence.events());

                evidence.reset();
                return CheckResult.flag("ReactionTime", confidenceFor(0.87, score, threshold), 2.0, explanation, details);
            }
        } else {
            evidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
        }
        return null;
    }

    /**
     * Compares the required-aim error against this player's own recent mouse-jitter floor (from
     * {@link net.lovelace.vesuvio.data.AimRingBuffer} via {@link AimFeatureExtractor}), rather than
     * a single fixed angle - see the call site's comment for why that is a meaningfully different
     * signal from PerfectAimLock.
     */
    private CheckResult checkAimConsistency(UserData data, double effectiveAngle, Entity target, long nowNanos) {
        if (config == null) return null;
        if (!data.getAimBuffer().isFull()) return null;

        float[] aimFeatures = AimFeatureExtractor.extract(data.getAimBuffer());
        double yawStd = aimFeatures[2];
        double pitchStd = aimFeatures[3];
        double jitterFloor = Math.max(config.getKillauraAimConsistencyMinJitterDegrees(), Math.min(yawStd, pitchStd) * 0.5);
        double maxError = config.getKillauraAimConsistencyMaxErrorDegrees();

        DecayingEvidence evidence = data.getAimConsistencyEvidence();
        if (effectiveAngle < Math.min(maxError, jitterFloor)) {
            double threshold = config.getKillauraAimConsistencyStreak();
            double score = evidence.reward(1.0, nowNanos, evidenceHalfLifeMs());
            if (score >= threshold && evidence.events() >= evidenceMinEvents()) {
                Map<String, Object> details = new HashMap<>();
                details.put("angle", effectiveAngle);
                details.put("jitterFloor", jitterFloor);
                details.put("yawStd", yawStd);
                details.put("pitchStd", pitchStd);
                details.put("score", score);
                details.put("threshold", threshold);
                details.put("hitsEvaluated", evidence.events());
                details.put("target", target.getName() != null ? target.getName() : target.getType().name());

                String explanation = String.format(Locale.US,
                        "Ошибка прицеливания (%.2f°) стабильно ниже собственного дрожания мыши игрока (%.2f°): свидетельства %.1f/%.1f за %d ударов",
                        effectiveAngle, jitterFloor, score, threshold, evidence.events());

                evidence.reset();
                return CheckResult.flag("AimConsistency", confidenceFor(0.86, score, threshold), 1.8, explanation, details);
            }
        } else {
            evidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
        }
        return null;
    }

    /**
     * Compares aim quality against target manoeuvring over the whole {@code AimTrackingBuffer}
     * window rather than a single attack - see the call site's comment for why this is the one
     * signal a humanized continuous killaura cannot cheaply defeat.
     *
     * @return {@code null} when there is not enough tracking data or the target was not moving
     *         enough to be informative, a {@link CheckResult} (pass or flag) otherwise
     */
    private CheckResult checkTrackingLag(UserData data, long nowNanos) {
        if (config == null || !config.isKillauraTrackingLagEnabled()) return null;

        int trackedSamples = data.getAimTrackingBuffer().getCount();
        int minSamples = config.getKillauraTrackingLagMinSamples();
        if (trackedSamples < minSamples) return null;

        float[] features = AimFeatureExtractor.extract(data.getAimBuffer(), data.getAimTrackingBuffer());
        double correlation = features[11];
        double meanTargetSpeed = features[12];
        double tightFraction = features[13];
        double signedBias = features[14];

        double minTargetSpeed = config.getKillauraTrackingLagMinTargetSpeedDegrees();
        if (meanTargetSpeed < minTargetSpeed) {
            // The target barely moved - a human and a recalculated angle look identical when
            // there is nothing to lag behind, so this window carries no information either way.
            return null;
        }

        double maxCorrelation = config.getKillauraTrackingLagMaxCorrelation();
        double maxBias = config.getKillauraTrackingLagMaxBiasDegrees();
        double minTightFraction = config.getKillauraTrackingLagMinTightFraction();

        DecayingEvidence evidence = data.getTrackingLagEvidence();
        boolean suspicious = correlation < maxCorrelation
                && Math.abs(signedBias) < maxBias
                && tightFraction > minTightFraction;

        if (suspicious) {
            double threshold = config.getKillauraTrackingLagStreak();
            double score = evidence.reward(1.0, nowNanos, evidenceHalfLifeMs());
            if (score >= threshold && evidence.events() >= evidenceMinEvents()) {
                Map<String, Object> details = new HashMap<>();
                details.put("correlation", correlation);
                details.put("signedBiasDegrees", signedBias);
                details.put("tightFraction", tightFraction);
                details.put("meanTargetSpeedDegrees", meanTargetSpeed);
                details.put("samples", trackedSamples);
                details.put("score", score);
                details.put("threshold", threshold);

                String explanation = String.format(Locale.US,
                        "Прицел остаётся точным (%.0f%% тактов с ошибкой <1°) и центрированным (смещение %.2f°) независимо от "
                                + "скорости цели (корреляция %.2f, движение %.1f°/такт) — свидетельства %.1f/%.1f",
                        tightFraction * 100.0, signedBias, correlation, meanTargetSpeed, score, threshold);

                evidence.reset();
                return CheckResult.flag("TrackingLag", confidenceFor(0.85, score, threshold), 1.8, explanation, details);
            }
        } else {
            evidence.relieve(evidenceCleanRelief(), nowNanos, evidenceHalfLifeMs());
        }
        return null;
    }

    /** Two events within about ten seconds: reward, and report whether the accumulator reached the bar. */
    private static boolean accumulates(DecayingEvidence evidence, long nowNanos) {
        double score = evidence.reward(1.0, nowNanos, 10_000);
        if (score >= 1.45 && evidence.events() >= 2) {
            evidence.reset();
            return true;
        }
        return false;
    }

    /**
     * Whether any sampled point of any of the boxes can be seen from the eye without a solid block in between - the same idea as
     * a "visible block face" test for block interaction. Samples: the centre, the six face centres and the eight corners pulled
     * slightly inward.
     */
    private static boolean anyPointVisible(org.bukkit.World world, Location eye, java.util.List<BoundingBox> boxes) {
        Vector origin = eye.toVector();
        for (BoundingBox box : boxes) {
            double[] xs = {box.getMinX() + 0.03, box.getCenterX(), box.getMaxX() - 0.03};
            double[] ys = {box.getMinY() + 0.03, box.getCenterY(), box.getMaxY() - 0.03};
            double[] zs = {box.getMinZ() + 0.03, box.getCenterZ(), box.getMaxZ() - 0.03};
            for (double x : xs) {
                for (double y : ys) {
                    for (double z : zs) {
                        Vector to = new Vector(x - origin.getX(), y - origin.getY(), z - origin.getZ());
                        double len = to.length();
                        if (len < 1e-6 || len > 8.0) continue;
                        RayTraceResult hit = world.rayTraceBlocks(eye, to.clone().multiply(1.0 / len), len,
                                FluidCollisionMode.NEVER, true);
                        if (hit == null || hit.getHitBlock() == null) return true;
                        Block hb = hit.getHitBlock();
                        boolean passable = !EnvironmentSnapshotService.blocksMeleeRay(hb);
                        if (passable || hit.getHitPosition().distance(origin) >= len - 0.05) return true;
                    }
                }
            }
        }
        return false;
    }

    /** Half-life of accumulated aim evidence - see {@link DecayingEvidence} and config.yml. */
    private double evidenceHalfLifeMs() {
        return config != null ? config.getKillauraEvidenceHalfLifeMs() : 4000.0;
    }

    /** How much weight one clean hit refunds. Deliberately a partial refund, never a reset. */
    private double evidenceCleanRelief() {
        return config != null ? config.getKillauraEvidenceCleanRelief() : 0.5;
    }

    /**
     * Minimum number of evaluated hits before any accumulator may produce a verdict. Without this
     * floor a player whose first few hits happen to look tight could reach the threshold on pure
     * chance, which is exactly the false positive the accumulator is meant to avoid.
     */
    private int evidenceMinEvents() {
        return config != null ? config.getKillauraEvidenceMinEvents() : 4;
    }

    /**
     * Nudges confidence up when the accumulator blew well past its threshold rather than creeping
     * over it, capped so an accumulator flag never reads as more certain than a hard geometric one.
     */
    private static double confidenceFor(double base, double score, double threshold) {
        if (threshold <= 0) return base;
        double overshoot = Math.max(0.0, (score - threshold) / threshold);
        return Math.min(base + 0.06, base + overshoot * 0.06);
    }

    /** Scales an "flag if metric > threshold"-style threshold down as sensitivity rises above 1.0. */
    private static double scaleThresholdUp(double baseThreshold, double sensitivity) {
        if (sensitivity <= 0) return baseThreshold;
        return baseThreshold / sensitivity;
    }

    /** Smallest angle (degrees) between {@code dir} and the ray from {@code eye} to any of several sample points on {@code box}. */
    private static double minAngleToBox(Location eye, Vector dir, BoundingBox box) {
        double eyeX = eye.getX(), eyeY = eye.getY(), eyeZ = eye.getZ();
        double cx = (box.getMinX() + box.getMaxX()) / 2.0;
        double cz = (box.getMinZ() + box.getMaxZ()) / 2.0;
        double centerY = (box.getMinY() + box.getMaxY()) / 2.0;
        double headY = box.getMinY() + (box.getMaxY() - box.getMinY()) * 0.85;
        double feetY = box.getMinY() + Math.min(0.1, (box.getMaxY() - box.getMinY()) * 0.1);
        double nearestX = clamp(eyeX, box.getMinX(), box.getMaxX());
        double nearestY = clamp(eyeY, box.getMinY(), box.getMaxY());
        double nearestZ = clamp(eyeZ, box.getMinZ(), box.getMaxZ());

        double minAngle = Double.MAX_VALUE;
        double[][] points = {
                {cx, centerY, cz},
                {cx, headY, cz},
                {cx, feetY, cz},
                {nearestX, nearestY, nearestZ}
        };
        for (double[] p : points) {
            Vector to = new Vector(p[0] - eyeX, p[1] - eyeY, p[2] - eyeZ);
            if (to.lengthSquared() < 1e-6) continue;
            double angle = angleTo(dir, to.normalize());
            if (angle < minAngle) minAngle = angle;
        }
        return minAngle == Double.MAX_VALUE ? 180.0 : minAngle;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double angleTo(Vector a, Vector bNormalized) {
        double dot = Math.max(-1.0, Math.min(1.0, a.dot(bNormalized)));
        return Math.toDegrees(Math.acos(dot));
    }

    /** Shortest angular distance between two degree values, wrapped to [0, 180]. */
    public static double angularDiff(float a, float b) {
        double raw = Math.abs(a - b) % 360.0;
        return raw > 180.0 ? 360.0 - raw : raw;
    }

    /**
     * Yaw (degrees) that would face a direction vector (dx, dy, dz) dead-on, matching the exact
     * convention CraftBukkit's own Location#setDirection uses (verified against its source):
     * yaw = atan2(-dx, dz).
     */
    public static float requiredYaw(double dx, double dz) {
        if (dx == 0 && dz == 0) return 0f;
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    /** Pitch (degrees) that would face a direction vector dead-on: pitch = atan2(-dy, hypot(dx,dz)). */
    public static float requiredPitch(double dx, double dy, double dz) {
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (dx == 0 && dz == 0) {
            return dy > 0 ? -90f : 90f;
        }
        return (float) Math.toDegrees(Math.atan2(-dy, horizontal));
    }
}
