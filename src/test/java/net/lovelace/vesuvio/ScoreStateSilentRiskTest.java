package net.lovelace.vesuvio;

import net.lovelace.vesuvio.data.UserData;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Silent risk (self-learning, anomaly memory, ensemble) must be bounded and must not postpone the clean decay. */
class ScoreStateSilentRiskTest {

    private static final long CLEAN_MS = 60_000L;

    @Test
    void silentRiskStopsAtTheCeiling() {
        UserData data = new UserData(UUID.randomUUID(), "Whisper");
        data.setRiskIndex(10.0);
        for (int i = 0; i < 1000; i++) data.adjustRiskSilent(4.2, 35.0);
        assertEquals(35.0, data.getRiskIndex(), 1e-9, "silent contributions must never pass the ceiling");
    }

    @Test
    void silentRiskNeverLowersRiskThatIsAlreadyAboveTheCeiling() {
        UserData data = new UserData(UUID.randomUUID(), "Flagged");
        data.setRiskIndex(60.0);
        data.adjustRiskSilent(5.0, 35.0);
        assertEquals(60.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void nonPositiveDeltaIsIgnored() {
        UserData data = new UserData(UUID.randomUUID(), "Zero");
        data.setRiskIndex(20.0);
        data.adjustRiskSilent(0.0, 35.0);
        data.adjustRiskSilent(-3.0, 35.0);
        assertEquals(20.0, data.getRiskIndex(), 1e-9);
    }

    @Test
    void silentRiskDoesNotRestartTheCleanDecayClock() {
        UserData data = new UserData(UUID.randomUUID(), "Decays");
        long t0 = System.currentTimeMillis();
        data.setRiskIndex(30.0);
        data.applyCleanDecay(t0, CLEAN_MS, 1.0, 10.0, 0.0);
        long later = t0 + CLEAN_MS + 10 * 60_000L;
        // A layer whispering right before the decay tick used to reset the "last bad" time and block the decay.
        data.adjustRiskSilent(1.0, 35.0);
        data.applyCleanDecay(later, CLEAN_MS, 1.0, 10.0, 0.0);
        assertTrue(data.getRiskIndex() < 30.0, "risk must decay despite silent contributions, was " + data.getRiskIndex());
    }

    @Test
    void anAcceptedFlagStillRestartsTheCleanDecayClock() {
        UserData data = new UserData(UUID.randomUUID(), "Flags");
        long t0 = System.currentTimeMillis();
        data.setRiskIndex(30.0);
        data.applyCleanDecay(t0, CLEAN_MS, 1.0, 10.0, 0.0);
        data.adjustRisk(5.0); // what FlagReporter does for an accepted flag
        double before = data.getRiskIndex();
        data.applyCleanDecay(t0 + 30_000L, CLEAN_MS, 1.0, 10.0, 0.0);
        assertEquals(before, data.getRiskIndex(), 1e-9, "no decay inside the clean window after a real flag");
    }
}
