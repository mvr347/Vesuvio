package net.lovelace.vesuvio;

import net.lovelace.vesuvio.config.ConfigManager;
import net.lovelace.vesuvio.pipeline.EnsembleScorer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.*;

/** A layer that did not run must leave the ensemble together with its weight, never count as "says clean". */
class EnsembleScorerTest {

    private static ConfigManager config() {
        YamlConfiguration yaml = new YamlConfiguration();
        Plugin plugin = (Plugin) Proxy.newProxyInstance(EnsembleScorerTest.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConfig" -> yaml;
                    case "saveDefaultConfig", "reloadConfig" -> null;
                    default -> 0;
                });
        return new ConfigManager(plugin);
    }

    @Test
    void absentLayersDoNotDiluteTheLayersThatSpoke() {
        ConfigManager c = config();
        double alone = EnsembleScorer.score(new EnsembleScorer.Inputs(0.9, null, null, 0.9f, null), c);
        double withZeros = EnsembleScorer.score(new EnsembleScorer.Inputs(0.9, null, 0.0, 0.9f, 0.0), c);
        assertEquals(0.9, alone, 1e-6, "only layers that spoke, both saying 0.9");
        assertTrue(withZeros < alone, "an explicit 0.0 is a real 'clean' opinion and does dilute");
    }

    @Test
    void selfLearnAndTemporalCountOnceTheyRun() {
        ConfigManager c = config();
        double without = EnsembleScorer.score(new EnsembleScorer.Inputs(0.5, null, null, 0.5f, null), c);
        double with = EnsembleScorer.score(new EnsembleScorer.Inputs(0.5, null, 1.0, 0.5f, 1.0), c);
        assertTrue(with > without);
    }
}
