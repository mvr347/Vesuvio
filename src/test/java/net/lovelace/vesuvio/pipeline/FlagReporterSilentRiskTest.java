package net.lovelace.vesuvio.pipeline;

import net.lovelace.vesuvio.config.ConfigManager;
import net.lovelace.vesuvio.data.UserData;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The gating of silent risk: the part of F-02 that ScoreState alone cannot prove. */
class FlagReporterSilentRiskTest {

    private static FlagReporter reporter(YamlConfiguration yaml) {
        Plugin plugin = (Plugin) Proxy.newProxyInstance(FlagReporterSilentRiskTest.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConfig" -> yaml;
                    case "saveDefaultConfig", "reloadConfig" -> null;
                    default -> 0;
                });
        // contributeRisk touches only the config and the player's data; the alert/DB/Discord/punishment deps are unused here.
        return new FlagReporter(new ConfigManager(plugin), null, null, null, null, null);
    }

    private static UserData player() {
        UserData data = new UserData(UUID.randomUUID(), "Subject");
        data.setRiskIndex(10.0);
        return data;
    }

    @Test
    void oneContributionPerSourcePerInterval() {
        FlagReporter r = reporter(new YamlConfiguration());
        UserData data = player();
        for (int i = 0; i < 50; i++) r.contributeRisk(data, "AimSelfLearn", 2.0);
        assertEquals(12.0, data.getRiskIndex(), 1e-9, "50 calls inside one reflag interval must add exactly once");
    }

    @Test
    void differentSourcesAreIndependent() {
        FlagReporter r = reporter(new YamlConfiguration());
        UserData data = player();
        r.contributeRisk(data, "AimSelfLearn", 2.0);
        r.contributeRisk(data, "ClickSelfLearn", 3.0);
        assertEquals(15.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void excludedCheckContributesNothing() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("punishments.excluded-checks", List.of("clickselflearn"));
        FlagReporter r = reporter(yaml);
        UserData data = player();
        r.contributeRisk(data, "ClickSelfLearn", 5.0);
        assertEquals(10.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void teleportGraceContributesNothing() {
        FlagReporter r = reporter(new YamlConfiguration());
        UserData data = player();
        data.recordTeleport();
        data.setRiskIndex(10.0);
        r.contributeRisk(data, "Ensemble", 5.0);
        assertEquals(10.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void nonPositiveDeltaContributesNothing() {
        FlagReporter r = reporter(new YamlConfiguration());
        UserData data = player();
        r.contributeRisk(data, "Ensemble", 0.0);
        r.contributeRisk(data, "Ensemble", -4.0);
        assertEquals(10.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void contributionsStopAtTheSilentCeiling() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("layers.statistical.reflag-interval-ms", 0); // no rate limit: only the ceiling is under test
        FlagReporter r = reporter(yaml);
        UserData data = player();
        for (int i = 0; i < 1000; i++) r.contributeRisk(data, "Ensemble", 4.0);
        assertEquals(35.0, data.getRiskIndex(), 1e-9);
    }
}
