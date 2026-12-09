package net.lovelace.vesuvio;

import net.lovelace.vesuvio.check.CheckResult;
import net.lovelace.vesuvio.check.combat.MoveDirectionCheck;
import net.lovelace.vesuvio.data.UserData;
import net.lovelace.vesuvio.engine.AttackSnapshot;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** MoveDirection runs a tick after the attack packet: it must judge the snapshot, never the live sprint flag or position. */
class MoveDirectionSnapshotTest {

    private static Player attacker() {
        return (Player) Proxy.newProxyInstance(MoveDirectionSnapshotTest.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getEyeLocation" -> new Location(null, 0, 1.62, 0);
                    case "getEyeHeight" -> 1.62;
                    case "getName" -> "Attacker";
                    case "getUniqueId" -> UUID.nameUUIDFromBytes("a".getBytes());
                    default -> throw new AssertionError("live attacker state must not be read: " + method.getName());
                });
    }

    private static Entity target(double x, double z) {
        return (Entity) Proxy.newProxyInstance(MoveDirectionSnapshotTest.class.getClassLoader(), new Class<?>[]{Entity.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLocation" -> new Location(null, x, 0, z);
                    case "getName" -> "Mob";
                    case "getType" -> org.bukkit.entity.EntityType.ZOMBIE;
                    default -> throw new AssertionError(method.getName());
                });
    }

    private static AttackSnapshot snapshot(boolean sprinting, boolean moveKnown, double dx, double dz) {
        return new AttackSnapshot(true, 0, 0, 0, true, 0f, 0f, System.nanoTime(), moveKnown, dx, dz, sprinting);
    }

    private static boolean anyFlag(AttackSnapshot attack, Entity target, int hits) {
        MoveDirectionCheck check = new MoveDirectionCheck();
        UserData data = new UserData(UUID.randomUUID(), "Subject");
        Player player = attacker();
        boolean flagged = false;
        for (int i = 0; i < hits; i++) {
            CheckResult r = check.check(player, target, data, attack, null, 50.0);
            flagged |= r.isFlag();
        }
        return flagged;
    }

    @Test
    void attackingAheadWhileSprintingNeverFlags() {
        assertFalse(anyFlag(snapshot(true, true, 0.28, 0.0), target(3, 0), 40));
    }

    @Test
    void attackingBehindWhileSprintingForwardAccumulatesToAFlag() {
        assertTrue(anyFlag(snapshot(true, true, 0.28, 0.0), target(-3, 0), 8));
    }

    @Test
    void oneSidewaysHitIsNotAVerdict() {
        assertFalse(anyFlag(snapshot(true, true, 0.28, 0.0), target(-3, 0), 1));
    }

    @Test
    void clientThatWasNotSprintingIsNotJudged() {
        // The server's own flag is never consulted (the proxy would throw): only the snapshot's client sprint state counts.
        assertFalse(anyFlag(snapshot(false, true, 0.28, 0.0), target(-3, 0), 40));
    }

    @Test
    void staleOrUnknownMovementIsNotJudged() {
        assertFalse(anyFlag(snapshot(true, false, 0.0, 0.0), target(-3, 0), 40));
    }

    @Test
    void noRttForAPlayerTargetMeansNoVerdict() {
        Player victim = (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLocation" -> new Location(null, -3, 0, 0);
                    case "getName" -> "Victim";
                    default -> throw new AssertionError(method.getName());
                });
        MoveDirectionCheck check = new MoveDirectionCheck();
        UserData data = new UserData(UUID.randomUUID(), "Subject");
        for (int i = 0; i < 20; i++) {
            assertFalse(check.check(attacker(), victim, data, snapshot(true, true, 0.28, 0.0), null, -1.0).isFlag());
        }
    }

    @Test
    void sprintStateDoesNotSurviveARespawnOrWorldChange() {
        UserData data = new UserData(UUID.randomUUID(), "Died");
        data.setClientSprinting(true);
        assertTrue(data.captureAttack(System.nanoTime()).clientSprinting());
        // Respawn and dimension changes arrive as a teleport; the new client entity is not sprinting and sends no STOP packet.
        data.recordTeleport();
        assertFalse(data.captureAttack(System.nanoTime()).clientSprinting());
    }
}
