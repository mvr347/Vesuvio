package net.lovelace.vesuvio;

import net.lovelace.vesuvio.data.UserData;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The client brand is attacker-controlled: it may not farm trust, and a cheat-brand penalty must survive the profile load. */
class BrandScoringTest {

    @Test
    void brandIsJudgedOncePerSession() {
        UserData data = new UserData(UUID.randomUUID(), "Spammer");
        assertTrue(data.tryScoreBrand());
        for (int i = 0; i < 20; i++) assertFalse(data.tryScoreBrand());
    }

    @Test
    void recognizedBrandBonusIsSessionOnlyAndCapped() {
        UserData data = new UserData(UUID.randomUUID(), "Lunar");
        double trust = data.getTrustScore();
        double risk = data.getRiskIndex();
        for (int i = 0; i < 20; i++) data.grantSessionTrustBonus();
        assertEquals(trust, data.getTrustScore(), 1e-9, "the bonus must not touch the persisted trust");
        assertEquals(risk, data.getRiskIndex(), 1e-9, "the bonus must not touch the persisted risk");
        assertEquals(5.0, data.getSessionTrustBonus(), 1e-9);
    }

    @Test
    void sessionBonusLowersSensitivityOnlyALittle() {
        UserData plain = new UserData(UUID.randomUUID(), "Plain");
        UserData lunar = new UserData(UUID.randomUUID(), "Lunar");
        lunar.grantSessionTrustBonus();
        double delta = plain.getSensitivityMultiplier() - lunar.getSensitivityMultiplier();
        assertTrue(delta > 0 && delta < 0.1, "a brand must never reach the 0.6 floor by itself, delta=" + delta);
    }

    @Test
    void cheatBrandPenaltyLandsAfterTheProfileLoadNotBefore() {
        UserData data = new UserData(UUID.randomUUID(), "Cheater");
        data.setTrustScore(80.0);
        data.setRiskIndex(0.0);
        data.flagCheatBrand(-40.0, 35.0);
        assertEquals(80.0, data.getTrustScore(), 1e-9, "not applied before the persisted values are known");
        // The asynchronous profile load restores the stored values ...
        data.setTrustScore(90.0);
        data.setRiskIndex(5.0);
        data.markProfileLoaded();
        // ... and the penalty is applied on top of them, once.
        assertEquals(50.0, data.getTrustScore(), 1e-9);
        assertEquals(40.0, data.getRiskIndex(), 1e-9);
        data.flagCheatBrand(-40.0, 35.0);
        data.markProfileLoaded();
        assertEquals(50.0, data.getTrustScore(), 1e-9, "never twice in one session");
    }

    @Test
    void cheatBrandSeenAfterTheProfileLoadIsAppliedImmediately() {
        UserData data = new UserData(UUID.randomUUID(), "LateCheater");
        data.setTrustScore(60.0);
        data.markProfileLoaded();
        data.flagCheatBrand(-40.0, 35.0);
        assertEquals(20.0, data.getTrustScore(), 1e-9);
    }
}
