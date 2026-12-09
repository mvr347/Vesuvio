package net.lovelace.vesuvio.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.Plugin;

import java.util.*;

/**
 * Strongly-typed access to Vesuvio configuration settings.
 *
 * Author: Lovelace
 */
public final class ConfigManager {


    private final Plugin plugin;
    private FileConfiguration config;

    public record PunishmentRule(int vlThreshold, String action, String command) {}

    private final List<PunishmentRule> punishmentRules = new ArrayList<>();
    private final Set<String> suspiciousBrands = new HashSet<>();
    private final Map<String, Boolean> silentChecks = new HashMap<>();
    /** Checks whose flags are logged and shown to staff but add no violation level (so they can never reach a kick or ban). */
    private final java.util.Set<String> punishmentExcludedChecks = new java.util.HashSet<>();

    /**
     * Global runtime kill-switch (/vesuvio toggle). Deliberately NOT read from config.yml and NOT
     * touched by {@link #reload()} - this is a live operational toggle (staff pausing detection for
     * an event, or to rule the anticheat itself out while chasing a false positive), not a
     * persisted setting. It always starts {@code true} on plugin enable: a kill switch that could
     * silently stay disabled across a restart is a security hole, not a feature. Packet listeners
     * and {@link net.lovelace.vesuvio.pipeline.CheckPipeline}'s dispatch entry points check this
     * before doing any packet-derived feature extraction, statistical/ONNX inference, or
     * punishment - see the class docs on those for the exact gating points. volatile: flipped from
     * the command-executing thread (main thread for a player sender), read from netty threads and
     * virtual-thread checks.
     */
    private final RuntimeControls runtimeControls = new RuntimeControls();

    public ConfigManager(Plugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public boolean isLoveEssentialIntegrationEnabled() {
        return config.getBoolean("integrations.loveessential.enabled", true);
    }

    public long getLoveEssentialTransitionMs() {
        return Math.clamp(config.getLong("integrations.loveessential.transition-ms", 500), 0, 2000);
    }

    public Set<String> getLoveEssentialStates() {
        return loveEssentialStates;
    }

    private volatile Set<String> loveEssentialStates =
            Set.of("SITTING", "LYING", "RIDING", "CARRYING", "DOWNED", "REVIVING", "GOD");

    // Executor settings take effect after a plugin/server restart.
    public boolean useVirtualThreads() { return config.getBoolean("settings.virtual-threads", true); }
    public int getWorkerCapacity() { return Math.clamp(config.getInt("settings.max-background-tasks", 2048), 32, 16384); }
    public int getInferenceParallelism() {
        return Math.clamp(config.getInt("settings.inference-parallelism", Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2))), 1, 32);
    }

    public boolean isAnticheatEnabled() {
        return runtimeControls.detectionEnabled();
    }

    /** @return the new state, so callers (the command) can report what actually happened. */
    public boolean setAnticheatEnabled(boolean enabled) {
        return runtimeControls.setDetection(enabled);
    }

    public RuntimeControls runtime() { return runtimeControls; }
    public boolean isPunishmentEnabled() { return runtimeControls.punishmentsEnabled(); }
    public boolean mayPunish() { return runtimeControls.mayPunish(); }
    public boolean setPunishmentEnabled(boolean enabled) { return runtimeControls.setPunishments(enabled); }

    public void reload() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        this.config = plugin.getConfig();
        if (config.isList("integrations.loveessential.states"))
            loveEssentialStates =
                    config.getStringList("integrations.loveessential.states").stream()
                            .map(x -> x.toUpperCase(java.util.Locale.ROOT))
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        else
            loveEssentialStates =
                    Set.of("SITTING", "LYING", "RIDING", "CARRYING", "DOWNED", "REVIVING", "GOD");

        punishmentRules.clear();
        var punishmentsSection = config.getConfigurationSection("punishments.thresholds");
        if (punishmentsSection != null) {
            for (String key : punishmentsSection.getKeys(false)) {
                try {
                    int vl = Integer.parseInt(key);
                    String action = punishmentsSection.getString(key + ".action", "log");
                    String cmd = punishmentsSection.getString(key + ".command", "");
                    punishmentRules.add(new PunishmentRule(vl, action, cmd));
                } catch (NumberFormatException ignored) {}
            }
            // Descending: PunishmentService#evaluate walks this list and fires the FIRST rule whose
            // threshold is met (with a non-blank command), then stops. With an ascending sort
            // that was always the lowest-severity rule (e.g. "kick" at VL 60), so a player who
            // blew straight past the "ban" threshold (VL 100) would only ever get kicked forever
            // - VL is never auto-reset after a punishment fires, so the loop hit the same low
            // threshold again next flag. Descending order makes the loop find the HIGHEST
            // (most severe) satisfied threshold instead, which is the correct escalation semantics.
            punishmentRules.sort(Comparator.comparingInt(PunishmentRule::vlThreshold).reversed());
        }

        suspiciousBrands.clear();
        suspiciousBrands.addAll(config.getStringList("mechanics.client-brand.suspicious-brands"));

        net.lovelace.vesuvio.data.UserData.setSensitivityCap(getSensitivityMaxMultiplier());
        punishmentExcludedChecks.clear();
        java.util.List<String> excluded = config.contains("punishments.excluded-checks")
                ? config.getStringList("punishments.excluded-checks")
                : java.util.List.of("phase", "invmove", "clickml", "aimml");
        for (String name : excluded) punishmentExcludedChecks.add(normalizeCheckName(name));

        silentChecks.clear();
        var silentSection = config.getConfigurationSection("mechanics.silent-checks");
        if (silentSection != null) {
            for (String key : silentSection.getKeys(false)) {
                silentChecks.put(normalizeCheckName(key), silentSection.getBoolean(key, false));
            }
        }
    }

    /**
     * Normalizes a check name for silent-checks lookup: lowercase with separators stripped, so
     * a readable hyphenated config key (e.g. "click-statistical") matches the actual check name
     * used at runtime (CheckResult.flag's checkName, e.g. "ClickStatistical" has no separator at
     * all). Without this, isSilent() previously never matched any hyphenated config key.
     */
    private static String normalizeCheckName(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    public String getPrefix() {
        return config.getString("settings.prefix", "<gradient:#ff4500:#ff8c00><b>[Vesuvio]</b></gradient> ");
    }

    public boolean isDebug() {
        return config.getBoolean("settings.debug", false);
    }

    // Layer 1
    public boolean isStatisticalEnabled() {
        return config.getBoolean("layers.statistical.enabled", true);
    }

    public double getStatisticalWeight() {
        return config.getDouble("layers.statistical.weight", 1.0);
    }

    public double getStatisticalCutoff() {
        return config.getDouble("layers.statistical.certainty-cutoff", 0.92);
    }

    // Layer 2
    public boolean isOnnxEnabled() {
        return config.getBoolean("layers.onnx.enabled", true);
    }

    public double getOnnxWeight() {
        return config.getDouble("layers.onnx.weight", 1.5);
    }

    public double getOnnxDefaultThreshold() {
        return config.getDouble("layers.onnx.default-threshold", 0.85);
    }

    public boolean isAutoRetrainEnabled() {
        return config.getBoolean("layers.onnx.auto-retrain.enabled", true);
    }

    public int getAutoRetrainIntervalHours() {
        return config.getInt("layers.onnx.auto-retrain.interval-hours", 24);
    }

    public int getAutoRetrainInitialDelayHours() {
        return config.getInt("layers.onnx.auto-retrain.initial-delay-hours", 2);
    }

    public int getAutoRetrainMinSamplesPerClass() {
        return config.getInt("layers.onnx.auto-retrain.min-samples-per-class", 150);
    }

    public int getAutoRetrainTimeoutMinutes() {
        return config.getInt("layers.onnx.auto-retrain.timeout-minutes", 15);
    }

    public String getAutoRetrainPythonExecutable() {
        return config.getString("layers.onnx.auto-retrain.python-executable", "python3");
    }

    /**
     * "logistic" (default, safest for unattended retraining on a possibly-small per-server
     * dataset), "histgb", or "mlp" - see scripts/train_models.py's --model-type. Nonlinear models
     * can pick up feature interactions a linear one structurally cannot, at the cost of needing
     * more data to validate well; left opt-in rather than the default for that reason.
     */
    public String getAutoRetrainModelType() {
        return config.getString("layers.onnx.auto-retrain.model-type", "logistic");
    }

    /**
     * Whether a retrained model must pass its evaluation report before being published. Without
     * this a model trained on a handful of near-duplicate windows goes straight to production.
     */
    public boolean isAutoRetrainQualityGateEnabled() {
        return config.getBoolean("layers.onnx.auto-retrain.quality-gate.enabled", true);
    }

    /**
     * Whether a retrained model that passes the quality gate is published immediately, or first
     * runs as a shadow candidate scoring live traffic without acting on it.
     *
     * <p>The gate's verdict comes from a held-out slice of the server's own historical dataset -
     * which was collected by the current pipeline and therefore under-represents whatever the
     * current pipeline is blind to. Shadow mode is how an operator sees what a candidate would
     * really have done before it can do it. Off by default: it needs someone to come back and
     * promote, and an unattended server is better served by the gate alone than by a candidate
     * nobody ever looks at.
     */
    public boolean isShadowModeEnabled() {
        return config.getBoolean("layers.onnx.auto-retrain.shadow-mode", false);
    }

    /** False-positive budget the training script picks its operating threshold against. */
    public double getAutoRetrainMaxFpr() {
        return config.getDouble("layers.onnx.auto-retrain.quality-gate.max-false-positive-rate", 0.001);
    }

    /**
     * Age at which a training sample counts half as much. The cheat landscape turns over - a
     * client from a year ago has since been rewritten - so a long-lived server's accumulated
     * history should not outvote the last few weeks. 0 disables age weighting.
     */
    public double getAutoRetrainSampleHalfLifeDays() {
        return config.getDouble("layers.onnx.auto-retrain.sample-half-life-days", 30.0);
    }

    /**
     * Whether the retrained classifier is wrapped in sigmoid (Platt) calibration, so its reported
     * probability can be taken at face value. Matters because every ONNX threshold in this file is
     * written as a probability; an uncalibrated model quietly gives those numbers a different
     * meaning after each retrain.
     */
    public boolean isAutoRetrainCalibrationEnabled() {
        return config.getBoolean("layers.onnx.auto-retrain.calibrate", true);
    }

    /** Expected calibration error above which a retrained model is not published. 0 disables the check. */
    public double getAutoRetrainMaxCalibrationError() {
        return config.getDouble("layers.onnx.auto-retrain.quality-gate.max-calibration-error", 0.25);
    }

    /** Precision at that budget below which a retrained model is not published. */
    public double getAutoRetrainMinPrecision() {
        return config.getDouble("layers.onnx.auto-retrain.quality-gate.min-precision", 0.90);
    }

    // Layer 3
    public boolean isSelfLearningEnabled() {
        return config.getBoolean("layers.self-learning.enabled", true);
    }

    public double getSelfLearningWeight() {
        return config.getDouble("layers.self-learning.weight", 1.2);
    }

    public double getActiveLearningMinProb() {
        return config.getDouble("layers.self-learning.active-learning.min-probability", 0.55);
    }

    public double getActiveLearningMaxProb() {
        return config.getDouble("layers.self-learning.active-learning.max-probability", 0.78);
    }

    public float getAnomalySimilarityThreshold() {
        return (float) config.getDouble("layers.self-learning.anomaly-memory.similarity-threshold", 0.78);
    }

    public double getAnomalyRiskBoost() {
        return config.getDouble("layers.self-learning.anomaly-memory.risk-boost-factor", 1.75);
    }

    public int getOnlineClassifierMinTrainedSamples() {
        return config.getInt("layers.self-learning.online-classifier.min-trained-samples-to-flag", 40);
    }

    public double getOnlineClassifierFlagThreshold() {
        return config.getDouble("layers.self-learning.online-classifier.flag-threshold", 0.90);
    }

    public double getOnlineClassifierSilentRiskThreshold() {
        return config.getDouble("layers.self-learning.online-classifier.silent-risk-threshold", 0.65);
    }

    // -------------------------------------------------------------
    // Rolling multi-window capture (see data.FeatureSnapshotHistory). A confirmed label used to
    // record exactly one feature window - the one in the buffer at the instant the ban fired,
    // which is the least representative moment of the session. These knobs control how many
    // earlier windows are kept and replayed under that same label.
    // -------------------------------------------------------------

    public boolean isAutoCollectHistoryEnabled() {
        return config.getBoolean("layers.self-learning.auto-collection.history.enabled", true);
    }

    /** How often each online player's feature vectors are snapshotted into their history. */
    public int getAutoCollectHistoryIntervalSeconds() {
        return config.getInt("layers.self-learning.auto-collection.history.interval-seconds", 45);
    }

    /** How many earlier windows a confirmed label may replay. */
    public int getAutoCollectHistoryMaxSamples() {
        return config.getInt("layers.self-learning.auto-collection.history.max-samples", 4);
    }

    /** Windows older than this are dropped - they describe a part of the session the label may not cover. */
    public int getAutoCollectHistoryMaxAgeMinutes() {
        return config.getInt("layers.self-learning.auto-collection.history.max-age-minutes", 10);
    }

    public boolean isAutoCollectionEnabled() {
        return config.getBoolean("layers.self-learning.auto-collection.enabled", true);
    }

    public double getAutoCollectLegitMinTrust() {
        return config.getDouble("layers.self-learning.auto-collection.legit-min-trust", 85.0);
    }

    public double getAutoCollectLegitMaxRisk() {
        return config.getDouble("layers.self-learning.auto-collection.legit-max-risk", 15.0);
    }

    public int getAutoCollectLegitIntervalMinutes() {
        return config.getInt("layers.self-learning.auto-collection.legit-interval-minutes", 15);
    }

    public boolean isAutoCollectCheatOnBan() {
        return config.getBoolean("layers.self-learning.auto-collection.cheat-on-ban", true);
    }

    public int getMaxDatasetSize() {
        return config.getInt("layers.self-learning.auto-collection.max-dataset-size", 50000);
    }

    // Ensemble scoring (see pipeline.EnsembleScorer) - combines per-layer signals into one
    // weighted score contributing a bounded, silent Risk adjustment when several independently
    // tuned layers all lean "suspect" even though none individually cleared its own flag threshold.
    public boolean isEnsembleScoringEnabled() {
        return config.getBoolean("layers.ensemble.enabled", true);
    }

    public double getEnsembleWeightStatistical() {
        return config.getDouble("layers.ensemble.weights.statistical", 1.0);
    }

    public double getEnsembleWeightOnnx() {
        return config.getDouble("layers.ensemble.weights.onnx", 1.5);
    }

    public double getEnsembleWeightSelfLearn() {
        return config.getDouble("layers.ensemble.weights.self-learn", 1.0);
    }

    public double getEnsembleWeightAnomaly() {
        return config.getDouble("layers.ensemble.weights.anomaly", 0.6);
    }

    public double getEnsembleWeightTemporal() {
        return config.getDouble("layers.ensemble.weights.temporal", 0.8);
    }

    /** Max Risk contributed per click evaluation by the ensemble score alone. */
    public double getEnsembleMaxRiskContribution() {
        return config.getDouble("layers.ensemble.max-risk-contribution", 6.0);
    }

    /**
     * How old the last ONNX probability may be before the ensemble stops counting it. Only reached
     * when no inference ran for the click being scored (model disabled, or throttled); past this
     * age the ONNX term is dropped from the fusion rather than defaulted to a clean 0.0.
     */
    public double getEnsembleMaxOnnxAgeMs() {
        return config.getDouble("layers.ensemble.max-onnx-age-ms", 3000.0);
    }

    /** Ensemble score must clear this before it contributes anything - avoids constant background noise. */
    public double getEnsembleRiskThreshold() {
        return config.getDouble("layers.ensemble.risk-threshold", 0.45);
    }

    // Mechanics
    public boolean isFingerprintingEnabled() {
        return config.getBoolean("mechanics.click-fingerprinting.enabled", true);
    }

    public double getFingerprintDeviationThreshold() {
        return config.getDouble("mechanics.click-fingerprinting.max-deviation", 0.65);
    }

    public double getFingerprintRiskPenalty() {
        return config.getDouble("mechanics.click-fingerprinting.risk-penalty", 25.0);
    }

    public boolean isTemporalConsistencyEnabled() {
        return config.getBoolean("mechanics.temporal-consistency.enabled", true);
    }

    public boolean isLagCompensationEnabled() {
        return config.getBoolean("mechanics.lag-compensation.enabled", true);
    }

    public double getMinServerTps() {
        return config.getDouble("mechanics.lag-compensation.min-tps", 18.0);
    }

    public long getSpikeCooldownMs() {
        return config.getLong("mechanics.lag-compensation.spike-cooldown-ms", 2000L);
    }

    public int getMaxPingSpikeMs() {
        return config.getInt("mechanics.lag-compensation.max-ping-spike-ms", 120);
    }

    public boolean isGcdAimEnabled() {
        return config.getBoolean("mechanics.gcd-aim.enabled", true);
    }

    public double getGcdAimMinRotation() {
        // Default matches GCDAimCheck's tuned MIN_ROTATION - lower catches smaller/subtler
        // aimbot rotations, at the cost of a bit more analysis noise on tiny mouse movements.
        return config.getDouble("mechanics.gcd-aim.min-rotation", 0.3);
    }

    public boolean isSnapAimEnabled() {
        return config.getBoolean("mechanics.snap-aim.enabled", true);
    }

    public double getSnapAimMinDegrees() {
        return config.getDouble("mechanics.snap-aim.min-degrees", 45.0);
    }

    public double getSnapAimMaxGapMs() {
        return config.getDouble("mechanics.snap-aim.max-gap-ms", 150.0);
    }

    public double getSnapAimMinMagnitudeRatio() {
        return config.getDouble("mechanics.snap-aim.min-magnitude-ratio", 0.5);
    }

    public double getSnapAimEvidenceHalfLifeMs() {
        return config.getDouble("mechanics.snap-aim.evidence.half-life-ms", 20_000.0);
    }

    public double getSnapAimEvidenceThreshold() {
        return config.getDouble("mechanics.snap-aim.evidence.threshold", 3.0);
    }

    public int getSnapAimEvidenceMinEvents() {
        return config.getInt("mechanics.snap-aim.evidence.min-events", 3);
    }

    public boolean isBadPacketsEnabled() {
        return config.getBoolean("mechanics.bad-packets.enabled", true);
    }

    public boolean isBadPacketsNoSwing() {
        return config.getBoolean("mechanics.bad-packets.no-swing", true);
    }

    public boolean isBadPacketsPitchBounds() {
        return config.getBoolean("mechanics.bad-packets.pitch-bounds", true);
    }

    public boolean isBadPacketsInventoryAttack() {
        return config.getBoolean("mechanics.bad-packets.inventory-attack", true);
    }

    public boolean isReachEnabled() {
        return config.getBoolean("mechanics.reach.enabled", true);
    }

    public double getMaxReach() {
        return config.getDouble("mechanics.reach.max-reach", 3.05);
    }

    public boolean isFlyEnabled() {
        return config.getBoolean("mechanics.movement.fly.enabled", true);
    }

    public boolean isSpeedEnabled() {
        return config.getBoolean("mechanics.movement.speed.enabled", true);
    }

    public boolean isNoFallEnabled() {
        return config.getBoolean("mechanics.movement.nofall.enabled", true);
    }

    public boolean isTimerEnabled() {
        return config.getBoolean("mechanics.movement.timer.enabled", true);
    }

    public boolean isStepEnabled() {
        return config.getBoolean("mechanics.movement.step.enabled", true);
    }

    public boolean isInvMoveEnabled() {
        return config.getBoolean("mechanics.movement.invmove.enabled", true);
    }

    public boolean isPhaseEnabled() {
        return config.getBoolean("mechanics.movement.phase.enabled", true);
    }

    /**
     * Disabled by default (2026-09-12): the "movement stream silent, transactions healthy"
     * signature this check looks for is also produced by legitimate client-side stalls it cannot
     * distinguish itself from - a GC pause, window focus loss throttling FPS (and, with it, the
     * client's own tick/packet rate), or opening an inventory/chat/F3 screen - since movement
     * packets are only produced by the client's main game loop while transactions are answered by
     * the Netty thread almost independently of it. Vesuvio also has no setback/position-correction
     * path (see the teleport-exemption branch in CheckPipeline#processMovement and TimerCheck's own
     * gap reset), so a real blink's "silence then one big catch-up jump" is exempted rather than
     * flagged by Speed/Phase/Timer either - this check was the only thing actually looking at the
     * silence itself. Left configurable rather than removed so it can be re-enabled if the false
     * positive causes above are ever more precisely excluded.
     */
    public boolean isBlinkEnabled() {
        return config.getBoolean("mechanics.movement.blink.enabled", false);
    }

    /** Silence (ms) past which a healthy-RTT gap starts being judged as a long-blink candidate. */
    public double getBlinkMinSilenceMs() {
        return config.getDouble("mechanics.movement.blink.min-silence-ms", 1550.0);
    }

    /** Absolute ceiling: past this, a silence is treated as a real outage regardless of RTT. */
    public double getBlinkMaxJudgedSilenceMs() {
        return config.getDouble("mechanics.movement.blink.max-judged-silence-ms", 10_000.0);
    }

    /** The transaction RTT must stay under (silence * this fraction) to count as "healthy". */
    public double getBlinkHealthyRttFraction() {
        return config.getDouble("mechanics.movement.blink.healthy-rtt-fraction", 0.5);
    }

    /** Occurrences required inside the sliding window before a long-blink candidate flags. */
    public int getBlinkRequiredStreak() {
        return config.getInt("mechanics.movement.blink.required-streak", 3);
    }

    /** Sliding-window length (ms) that occurrence counting looks back across. */
    public long getBlinkWindowMs() {
        return config.getLong("mechanics.movement.blink.window-ms", 120_000L);
    }

    /** Lower bound (ms) of the "short blink" silence band - above vanilla's ~1000ms reminder ceiling. */
    public double getBlinkShortSilenceMinMs() {
        return config.getDouble("mechanics.movement.blink.short-silence-min-ms", 900.0);
    }

    /** Extra occurrences a short-blink candidate needs beyond the normal streak requirement. */
    public int getBlinkShortStreakBonus() {
        return config.getInt("mechanics.movement.blink.short-streak-bonus", 2);
    }

    /** Extra displacement (blocks), beyond what elapsed time plausibly explains, that counts as a release burst. */
    public double getBlinkReleaseBurstMinBlocks() {
        return config.getDouble("mechanics.movement.blink.release-burst-min-blocks", 1.6);
    }

    /** How long (ms) after a silence-breaking packet a release-burst confirmation is still accepted. */
    public double getBlinkReleaseBurstWindowMs() {
        return config.getDouble("mechanics.movement.blink.release-burst-window-ms", 400.0);
    }

    /**
     * When true (default), a silence only flags if something proved the client's main loop was
     * still running through it (swing/attack), or if the release produced a queued-packet flush /
     * unexplained jump. Setting this false restores the old streak-only behaviour, which cannot
     * distinguish a blink from an ordinary client-side freeze - see BlinkCheck's class javadoc.
     */
    public boolean isBlinkActivityProofRequired() {
        return config.getBoolean("mechanics.movement.blink.activity-proof-required", true);
    }

    /** Window (ms) after a silence in which movement packets are counted for a flush burst. */
    public double getBlinkFlushWindowMs() {
        return config.getDouble("mechanics.movement.blink.flush-window-ms", 300.0);
    }

    /** Movement packets inside the flush window that count as a replayed queue rather than catch-up. */
    public int getBlinkFlushMinPackets() {
        return config.getInt("mechanics.movement.blink.flush-min-packets", 14);
    }

    /**
     * How many ticks a client runs in one frame when catching up after a freeze. Vanilla clamps
     * this at 10 and discards the rest of the backlog; it is exposed only so the derived flush
     * ceiling can be adjusted for a client that behaves differently.
     */
    public int getBlinkCatchUpTickClamp() {
        return config.getInt("mechanics.movement.blink.catch-up-tick-clamp", 10);
    }

    /**
     * Slack on the packet-accounting budget, for packet-order slop. Not a detection threshold: the
     * budget itself is derived from the client's catch-up clamp and the time it has acknowledged.
     */
    public int getBlinkBurstSlop() {
        return config.getInt("mechanics.movement.blink.burst-slop", 2);
    }

    /**
     * Guard band at both edges of the silence when looking for main-loop activity. The client's
     * own recovery tick emits a queued swing immediately before the movement packet that ends the
     * silence, so activity at the edges proves nothing - see BlinkCheck.
     */
    public double getBlinkActivityGuardMs() {
        return config.getDouble("mechanics.movement.blink.activity-guard-ms", 250.0);
    }

    public boolean isVelocityEnabled() {
        return config.getBoolean("mechanics.movement.velocity.enabled", true);
    }

    public boolean isElytraEnabled() {
        return config.getBoolean("mechanics.movement.elytra.enabled", true);
    }

    public boolean isRiptideExemptionEnabled() {
        return config.getBoolean("mechanics.movement.riptide-exemption.enabled", true);
    }

    public boolean isLungeExemptionEnabled() {
        return config.getBoolean("mechanics.movement.lunge-exemption.enabled", true);
    }

    public boolean isPistonExemptionEnabled() {
        return config.getBoolean("mechanics.movement.piston-exemption.enabled", true);
    }

    public double getPistonExemptionRadius() {
        return config.getDouble("mechanics.movement.piston-exemption.radius", 1.5);
    }

    /**
     * Whether the latency compensator should prefer transaction round-trip times over Bukkit's
     * KeepAlive-derived ping. Configurable only so an operator can fall back if a proxy or
     * protocol-rewriting plugin interferes with the transaction packets.
     */
    public boolean isTransactionLatencyEnabled() {
        return config.getBoolean("mechanics.latency.transactions.enabled", true);
    }

    /** Unanswered-transaction age (ms) past which a client is treated as withholding acks. */
    public double getTransactionStallMs() {
        return config.getDouble("mechanics.latency.transactions.stall-ms", 1200.0);
    }

    public boolean isBanEvasionEnabled() {
        return config.getBoolean("mechanics.ban-evasion.enabled", true);
    }

    public boolean isBanEvasionIpCheckEnabled() {
        return config.getBoolean("mechanics.ban-evasion.ip-check", true);
    }

    public boolean isBanEvasionSignatureCheckEnabled() {
        return config.getBoolean("mechanics.ban-evasion.signature-check", true);
    }

    public float getBanEvasionSignatureThreshold() {
        return (float) config.getDouble("mechanics.ban-evasion.signature-threshold", 0.86);
    }

    public int getBanEvasionSignatureScanLimit() {
        return config.getInt("mechanics.ban-evasion.signature-scan-limit", 1000);
    }

    public double getBanEvasionIpMatchRisk() {
        return config.getDouble("mechanics.ban-evasion.ip-match-risk", 45.0);
    }

    public double getBanEvasionSignatureMatchRisk() {
        return config.getDouble("mechanics.ban-evasion.signature-match-risk", 25.0);
    }

    public boolean isKillauraAngleEnabled() {
        return config.getBoolean("mechanics.combat.angle.enabled", true);
    }

    public double getKillauraFovLimitDegrees() {
        return config.getDouble("mechanics.combat.killaura.fov-limit-degrees", 75.0);
    }

    public double getKillauraSilentAimAngleDegrees() {
        return config.getDouble("mechanics.combat.killaura.silent-aim-angle-degrees", 45.0);
    }

    public double getKillauraHitboxExpand() {
        return config.getDouble("mechanics.combat.killaura.hitbox-expand", 0.28);
    }

    public double getKillauraPingBufferHigh() {
        return config.getDouble("mechanics.combat.killaura.ping-buffer-high", 0.20);
    }

    public double getKillauraPingBufferLow() {
        return config.getDouble("mechanics.combat.killaura.ping-buffer-low", 0.08);
    }

    public double getKillauraPingBufferThresholdMs() {
        return config.getDouble("mechanics.combat.killaura.ping-buffer-threshold-ms", 120.0);
    }

    public double getKillauraWallhitTolerance() {
        return config.getDouble("mechanics.combat.killaura.wallhit-tolerance", 0.35);
    }

    public double getKillauraPerfectAimAngleDegrees() {
        return config.getDouble("mechanics.combat.killaura.perfect-aim.angle-degrees", 0.6);
    }

    public int getKillauraPerfectAimStreak() {
        return config.getInt("mechanics.combat.killaura.perfect-aim.streak", 6);
    }

    public double getKillauraStaticTrackingTargetDeltaDegrees() {
        return config.getDouble("mechanics.combat.killaura.static-tracking.target-delta-degrees", 4.0);
    }

    public double getKillauraStaticTrackingPlayerDeltaDegrees() {
        return config.getDouble("mechanics.combat.killaura.static-tracking.player-delta-degrees", 0.5);
    }

    public double getKillauraStaticTrackingMaxAngleDegrees() {
        return config.getDouble("mechanics.combat.killaura.static-tracking.max-angle-degrees", 10.0);
    }

    public int getKillauraStaticTrackingStreak() {
        return config.getInt("mechanics.combat.killaura.static-tracking.streak", 3);
    }

    /** ReactionTime is off by default: it can only ever be a rough proxy and flagged near-perfect trackers (2026-11-11). */
    public boolean isKillauraReactionEnabled() {
        return config.getBoolean("mechanics.combat.killaura.reaction.enabled", false);
    }

    public double getKillauraReactionMinMs() {
        return config.getDouble("mechanics.combat.killaura.reaction.min-ms", 35.0);
    }

    public int getKillauraReactionStreak() {
        return config.getInt("mechanics.combat.killaura.reaction.streak", 5);
    }

    public double getKillauraReactionSignificantRotationDegrees() {
        return config.getDouble("mechanics.combat.killaura.reaction.significant-rotation-degrees", 2.0);
    }

    public double getKillauraTargetSwitchWindowMs() {
        return config.getDouble("mechanics.combat.killaura.target-switch.window-ms", 600.0);
    }

    public double getKillauraTargetSwitchMinRequiredDeltaDegrees() {
        return config.getDouble("mechanics.combat.killaura.target-switch.min-required-delta-degrees", 20.0);
    }

    public double getKillauraTargetSwitchMaxLookDeltaDegrees() {
        return config.getDouble("mechanics.combat.killaura.target-switch.max-look-delta-degrees", 3.0);
    }

    public int getKillauraTargetSwitchStreak() {
        return config.getInt("mechanics.combat.killaura.target-switch.streak", 3);
    }

    public double getKillauraAimConsistencyMaxErrorDegrees() {
        return config.getDouble("mechanics.combat.killaura.aim-consistency.max-error-degrees", 1.2);
    }

    public double getKillauraAimConsistencyMinJitterDegrees() {
        return config.getDouble("mechanics.combat.killaura.aim-consistency.min-jitter-degrees", 0.15);
    }

    public int getKillauraAimConsistencyStreak() {
        return config.getInt("mechanics.combat.killaura.aim-consistency.streak", 8);
    }

    public boolean isKillauraTrackingLagEnabled() {
        return config.getBoolean("mechanics.combat.killaura.tracking-lag.enabled", true);
    }

    public int getKillauraTrackingLagMinSamples() {
        return config.getInt("mechanics.combat.killaura.tracking-lag.min-samples", 24);
    }

    public double getKillauraTrackingLagMinTargetSpeedDegrees() {
        return config.getDouble("mechanics.combat.killaura.tracking-lag.min-target-speed-degrees", 3.0);
    }

    public double getKillauraTrackingLagMaxCorrelation() {
        return config.getDouble("mechanics.combat.killaura.tracking-lag.max-correlation", 0.15);
    }

    public double getKillauraTrackingLagMaxBiasDegrees() {
        return config.getDouble("mechanics.combat.killaura.tracking-lag.max-bias-degrees", 1.0);
    }

    public double getKillauraTrackingLagMinTightFraction() {
        return config.getDouble("mechanics.combat.killaura.tracking-lag.min-tight-fraction", 0.55);
    }

    public int getKillauraTrackingLagStreak() {
        return config.getInt("mechanics.combat.killaura.tracking-lag.streak", 5);
    }

    // -------------------------------------------------------------
    // Shared evidence-accumulator behaviour for the aim sub-checks (perfect-aim, static-tracking,
    // reaction, target-switch, aim-consistency). Each sub-check's existing `streak` value is reused
    // as the score threshold - one suspicious hit is still worth 1.0, so tuned values keep their
    // meaning - but a clean hit now only refunds `clean-relief` instead of wiping the counter, and
    // unused evidence fades with `half-life-ms`. See data.DecayingEvidence for the reasoning.
    // -------------------------------------------------------------

    public double getKillauraEvidenceHalfLifeMs() {
        return config.getDouble("mechanics.combat.killaura.evidence.half-life-ms", 4000.0);
    }

    public double getKillauraEvidenceCleanRelief() {
        return config.getDouble("mechanics.combat.killaura.evidence.clean-relief", 0.5);
    }

    public int getKillauraEvidenceMinEvents() {
        return config.getInt("mechanics.combat.killaura.evidence.min-events", 4);
    }

    public boolean isKillauraDynamicSensitivityEnabled() {
        return config.getBoolean("mechanics.combat.killaura.dynamic-sensitivity", true);
    }

    // Strafe-reversal sensorimotor-latency check (see check.statistical.StrafeReversalCheck).
    public boolean isStrafeReversalEnabled() {
        return config.getBoolean("mechanics.combat.strafe-reversal.enabled", true);
    }

    /** Degrees per tick the target's required angle must be moving, both before and after, to count as a reversal. */
    public double getStrafeReversalMinSpeedDegrees() {
        return config.getDouble("mechanics.combat.strafe-reversal.min-speed-degrees", 1.5);
    }

    /** How many ticks after a reversal the camera's response is still looked for. */
    public int getStrafeReversalMaxResponseTicks() {
        return config.getInt("mechanics.combat.strafe-reversal.max-response-ticks", 10);
    }

    /** Response this fast (ticks) is faster than human sensorimotor delay allows. */
    public int getStrafeReversalFastResponseTicks() {
        return config.getInt("mechanics.combat.strafe-reversal.fast-response-ticks", 1);
    }

    /** Response at least this slow (ticks) is squarely in the human range and credits the player back. */
    public int getStrafeReversalHumanResponseTicks() {
        return config.getInt("mechanics.combat.strafe-reversal.human-response-ticks", 3);
    }

    public double getStrafeReversalScorePerFastEvent() {
        return config.getDouble("mechanics.combat.strafe-reversal.score-per-fast-event", 1.0);
    }

    public double getStrafeReversalDecayPerHumanEvent() {
        return config.getDouble("mechanics.combat.strafe-reversal.decay-per-human-event", 0.5);
    }

    public int getStrafeReversalMinEvents() {
        return config.getInt("mechanics.combat.strafe-reversal.min-events", 8);
    }

    public double getStrafeReversalHalfLifeMs() {
        return config.getDouble("mechanics.combat.strafe-reversal.half-life-ms", 60_000.0);
    }

    public double getStrafeReversalFlagScore() {
        return config.getDouble("mechanics.combat.strafe-reversal.flag-score", 6.0);
    }

    public long getStrafeReversalIntervalMs() {
        return config.getLong("mechanics.combat.strafe-reversal.analysis-interval-ms", 500L);
    }

    public boolean isAutoCriticalsEnabled() {
        return config.getBoolean("mechanics.combat.autocriticals.enabled", true);
    }

    public boolean isBackTrackEnabled() {
        return config.getBoolean("mechanics.combat.backtrack.enabled", true);
    }

    public boolean isMoveDirectionEnabled() {
        return config.getBoolean("mechanics.combat.movedirection.enabled", true);
    }

    public boolean isBaritoneEnabled() {
        return config.getBoolean("mechanics.movement.baritone.enabled", true);
    }

    public boolean isNpcTrapEnabled() {
        return config.getBoolean("mechanics.combat.npctrap.enabled", true);
    }

    public long getNpcTrapCooldownSeconds() {
        return config.getLong("mechanics.combat.npctrap.cooldown-seconds", 30L);
    }

    public long getNpcTrapLifetimeSeconds() {
        return config.getLong("mechanics.combat.npctrap.lifetime-seconds", 8L);
    }

    public boolean isAirPlaceEnabled() {
        return config.getBoolean("mechanics.world.airplace.enabled", true);
    }

    public boolean isScaffoldEnabled() {
        return config.getBoolean("mechanics.world.scaffold.enabled", true);
    }

    public boolean isFastBreakEnabled() {
        return config.getBoolean("mechanics.world.fastbreak.enabled", true);
    }

    /** Break this much faster than the vanilla minimum and one block is already conclusive. */
    public double getFastBreakConclusiveRatio() {
        return config.getDouble("mechanics.world.fastbreak.conclusive-ratio", 0.5);
    }

    /** Below this fraction of the vanilla minimum a break is suspicious but not yet judged alone. */
    public double getFastBreakSuspiciousRatio() {
        return config.getDouble("mechanics.world.fastbreak.suspicious-ratio", 0.85);
    }

    public double getFastBreakEvidenceHalfLifeMs() {
        return config.getDouble("mechanics.world.fastbreak.evidence.half-life-ms", 20000.0);
    }

    public double getFastBreakEvidenceThreshold() {
        return config.getDouble("mechanics.world.fastbreak.evidence.threshold", 4.0);
    }

    public int getFastBreakEvidenceMinEvents() {
        return config.getInt("mechanics.world.fastbreak.evidence.min-events", 6);
    }

    public boolean isVehicleFlyEnabled() {
        return config.getBoolean("mechanics.world.vehiclefly.enabled", true);
    }

    public boolean isVehicleClipEnabled() {
        return config.getBoolean("mechanics.world.vehicleclip.enabled", true);
    }

    public boolean isTowerEnabled() {
        return config.getBoolean("mechanics.world.tower.enabled", true);
    }

    public boolean isFastPlaceEnabled() {
        return config.getBoolean("mechanics.world.fastplace.enabled", true);
    }

    public boolean isBlockReachEnabled() {
        return config.getBoolean("mechanics.world.blockreach.enabled", true);
    }

    public boolean isGhostHandEnabled() {
        return config.getBoolean("mechanics.world.ghosthand.enabled", true);
    }

    public boolean isFastEatEnabled() {
        return config.getBoolean("mechanics.item.fasteat.enabled", true);
    }

    public boolean isFastBowEnabled() {
        return config.getBoolean("mechanics.item.fastbow.enabled", true);
    }

    public boolean isGhostBlockResyncEnabled() {
        return config.getBoolean("mechanics.world.ghostblockresync.enabled", true);
    }

    public boolean isWavePunishmentEnabled() {
        return config.getBoolean("punishments.wave.enabled", true);
    }

    public int getWaveIntervalMinutes() {
        return config.getInt("punishments.wave.interval-minutes", 60);
    }

    public boolean isWaveBroadcastEnabled() {
        return config.getBoolean("punishments.wave.broadcast-announcement", true);
    }

    public boolean isDiscordEnabled() {
        return config.getBoolean("staff.discord.enabled", false);
    }

    public String getDiscordWebhookUrl() {
        return config.getString("staff.discord.webhook-url", "");
    }

    public double getDiscordMinRisk() {
        return config.getDouble("staff.discord.min-risk-to-send", 70.0);
    }

    /** True when flags of this check are recorded for staff but must not add violation level or risk. */
    public boolean isExcludedFromPunishment(String checkName) {
        if (checkName == null) return false;
        return punishmentExcludedChecks.contains(normalizeCheckName(checkName));
    }

    public boolean isSilent(String checkName) {
        if (checkName == null) return false;
        return silentChecks.getOrDefault(normalizeCheckName(checkName), false);
    }

    public boolean isBrandCheckEnabled() {
        return config.getBoolean("mechanics.client-brand.enabled", true);
    }

    public Set<String> getSuspiciousBrands() {
        return Collections.unmodifiableSet(suspiciousBrands);
    }

    // Scoring
    public double getInitialTrust() {
        return config.getDouble("scoring.trust.initial", 50.0);
    }

    public double getHighRiskThreshold() {
        return config.getDouble("scoring.risk.high-risk-threshold", 75.0);
    }

    public long getAlertMinIntervalMs() { return config.getLong("staff.smart-alerts.min-interval-ms", 1500L); }

    public double getRiskCleanSeconds() { return config.getDouble("scoring.risk.clean-seconds", 60.0); }
    public double getRiskDecayPerMinute() { return config.getDouble("scoring.risk.decay-per-minute", 1.0); }
    public double getRiskFloor() { return config.getDouble("scoring.risk.floor", 10.0); }
    public double getTrustDecayCleanHours() { return config.getDouble("scoring.trust.decay-clean-hours", 1.5); }
    public double getSensitivityMaxMultiplier() { return config.getDouble("scoring.sensitivity.max-multiplier", 1.3); }
    public double getSilentRiskCeiling() { return config.getDouble("scoring.risk.silent-ceiling", 35.0); }
    public long getStatisticalReflagIntervalMs() { return config.getLong("layers.statistical.reflag-interval-ms", 4000L); }

    public double getVlDecayAmount() {
        return config.getDouble("scoring.vl.decay-amount", 1.0);
    }

    public double getVlDecaySeconds() {
        return config.getDouble("scoring.vl.decay-seconds", 2.0);
    }

    // Web


    // Database
    public String getDatabaseType() {
        return config.getString("database.type", "sqlite");
    }

    public String getSqliteFileName() {
        return config.getString("database.sqlite.file", "vesuvio.db");
    }

    public String getPostgresHost() {
        return config.getString("database.postgresql.host", "localhost");
    }

    public int getPostgresPort() {
        return config.getInt("database.postgresql.port", 5432);
    }

    public String getPostgresDatabase() {
        return config.getString("database.postgresql.database", "vesuvio");
    }

    public String getPostgresUser() {
        return config.getString("database.postgresql.username", "postgres");
    }

    public String getPostgresPassword() {
        return config.getString("database.postgresql.password", "password");
    }

    public int getDatabasePoolSize() {
        return config.getInt("database.pool.maximum-pool-size", 8);
    }

    public List<PunishmentRule> getPunishmentRules() {
        return Collections.unmodifiableList(punishmentRules);
    }
}
