package net.lovelace.vesuvio.pipeline;

import net.lovelace.vesuvio.config.ConfigManager;

/**
 * Combines the independent per-layer signals CheckPipeline already computes for a click
 * evaluation (statistical confidence, ONNX probability, self-learning classifier probability,
 * anomaly-repeat score, temporal-consistency confidence) into one weighted score, instead of each
 * layer's flag/no-flag decision acting in isolation.
 *
 * <p>Deliberately additive rather than a replacement for the existing per-layer VL/Risk additions:
 * those thresholds are individually tuned and battle-tested, and rebuilding the whole scoring
 * pipeline around a single fused number is a much larger, riskier change than what was asked for
 * here. This instead answers "how much do the layers agree with each other right now", contributing
 * a bounded Risk adjustment when several independently-tuned signals point the same way even though
 * none of them individually cleared its own flag threshold - the "silent-only contribution" case
 * explicitly called out in the design.
 *
 * Author: Lovelace
 */
public final class EnsembleScorer {

    private EnsembleScorer() {}

    /**
     * @param selfLearnProbability {@code null} when the self-learning layer is off or not yet trained enough to speak
     * @param temporalConfidence   {@code null} when the temporal-consistency layer is off
     * @param onnxProbability the ONNX layer's probability for the evaluation being scored, or
     *                        {@code null} when that layer produced nothing usable for it - the
     *                        model is disabled, inference was throttled, or the only available
     *                        probability is stale. A missing signal is dropped from the fusion
     *                        along with its weight rather than substituted with 0.0: feeding a
     *                        zero would make "the model has not spoken" read as "the model says
     *                        this player is clean", diluting the signals that did speak.
     */
    public record Inputs(
            double statisticalConfidence,
            Double onnxProbability,
            Double selfLearnProbability,
            float anomalyRepeatScore,
            Double temporalConfidence
    ) {}

    /** Weighted mean of the (already 0..1-ish) per-layer signals that are present, clamped to [0, 1]. */
    public static double score(Inputs in, ConfigManager config) {
        if (in == null || config == null) return 0.0;
        double weighted =
                config.getEnsembleWeightStatistical() * in.statisticalConfidence()
                        + config.getEnsembleWeightAnomaly() * in.anomalyRepeatScore();
        double totalWeight = config.getEnsembleWeightStatistical() + config.getEnsembleWeightAnomaly();

        // Same rule as ONNX: a layer that did not run (disabled, undertrained) is dropped together with its weight.
        if (in.selfLearnProbability() != null) {
            weighted += config.getEnsembleWeightSelfLearn() * in.selfLearnProbability();
            totalWeight += config.getEnsembleWeightSelfLearn();
        }
        if (in.temporalConfidence() != null) {
            weighted += config.getEnsembleWeightTemporal() * in.temporalConfidence();
            totalWeight += config.getEnsembleWeightTemporal();
        }

        if (in.onnxProbability() != null) {
            weighted += config.getEnsembleWeightOnnx() * in.onnxProbability();
            totalWeight += config.getEnsembleWeightOnnx();
        }

        if (totalWeight <= 0) return 0.0;
        return Math.max(0.0, Math.min(1.0, weighted / totalWeight));
    }
}
