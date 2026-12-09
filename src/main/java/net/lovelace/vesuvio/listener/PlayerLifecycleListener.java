package net.lovelace.vesuvio.listener;

import net.lovelace.vesuvio.check.CheckResult;
import net.lovelace.vesuvio.check.selflearning.SelfLearningManager;
import net.lovelace.vesuvio.config.ConfigManager;
import net.lovelace.vesuvio.data.UserData;
import net.lovelace.vesuvio.data.UserDataManager;
import net.lovelace.vesuvio.evasion.BanEvasionManager;
import net.lovelace.vesuvio.packet.BrandPacketListener;
import net.lovelace.vesuvio.pipeline.CheckPipeline;
import net.lovelace.vesuvio.staff.SpectateManager;
import net.lovelace.vesuvio.storage.DatabaseManager;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.lovelace.vesuvio.engine.AsyncTasks;
import net.lovelace.vesuvio.engine.EnvironmentSnapshotService;
import net.lovelace.vesuvio.engine.HitboxHistoryTracker;
import net.lovelace.vesuvio.engine.LagCompensator;
import net.lovelace.vesuvio.engine.TransactionManager;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;

/**
 * Handles Bukkit player join and quit lifecycle events.
 * Ensures clean memory allocation and state synchronization.
 *
 * Author: Lovelace
 */
public final class PlayerLifecycleListener implements Listener {

    private final UserDataManager userDataManager;
    private final DatabaseManager databaseManager;
    private final SpectateManager spectateManager;
    private final BrandPacketListener brandListener;
    private final LagCompensator lagCompensator;
    private final HitboxHistoryTracker hitboxTracker;
    private final TransactionManager transactionManager;
    private final EnvironmentSnapshotService environmentSnapshotService;
    private final WorldInteractionListener worldInteractionListener;
    private final SelfLearningManager selfLearningManager;
    private final BanEvasionManager banEvasionManager;
    private final CheckPipeline checkPipeline;
    private final ConfigManager config;
    private final Executor backgroundExecutor;

    public PlayerLifecycleListener(UserDataManager userDataManager,
                                   DatabaseManager databaseManager,
                                   SpectateManager spectateManager,
                                   BrandPacketListener brandListener,
                                   LagCompensator lagCompensator,
                                   HitboxHistoryTracker hitboxTracker,
                                   TransactionManager transactionManager,
                                   EnvironmentSnapshotService environmentSnapshotService,
                                   WorldInteractionListener worldInteractionListener,
                                   SelfLearningManager selfLearningManager,
                                   BanEvasionManager banEvasionManager,
                                   CheckPipeline checkPipeline,
                                   ConfigManager config, Executor backgroundExecutor) {
        this.backgroundExecutor = backgroundExecutor;
        this.userDataManager = userDataManager;
        this.databaseManager = databaseManager;
        this.spectateManager = spectateManager;
        this.brandListener = brandListener;
        this.lagCompensator = lagCompensator;
        this.hitboxTracker = hitboxTracker;
        this.transactionManager = transactionManager;
        this.environmentSnapshotService = environmentSnapshotService;
        this.worldInteractionListener = worldInteractionListener;
        this.selfLearningManager = selfLearningManager;
        this.banEvasionManager = banEvasionManager;
        this.checkPipeline = checkPipeline;
        this.config = config;
    }

    private void runBackground(Runnable task) {
        AsyncTasks.run(task, backgroundExecutor).exceptionally(failure -> {
            Logger.getLogger("Vesuvio").log(Level.WARNING,
                    "Не удалось выполнить фоновую задачу входа игрока", failure);
            return null;
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UserData data = userDataManager.getOrCreate(player);

        UUID playerId = player.getUniqueId();
        // Asynchronously load persistent player metrics from database
        runBackground(() -> {
            try {
                DatabaseManager.PlayerProfile profile = databaseManager.loadPlayer(playerId);
                if (userDataManager.get(playerId) != data) return;
                if (profile != null) {
                    data.setTrustScore(profile.trustScore());
                    data.setRiskIndex(profile.riskScore());
                    data.setManualSuspect(profile.isSuspect());
                    if (profile.clientBrand() != null && !profile.clientBrand().isBlank()) {
                        data.setClientBrand(profile.clientBrand());
                    }
                }
            } finally {
                // After the persisted values are in place (or the load failed): a cheat-brand penalty recorded earlier lands now.
                data.markProfileLoaded();
            }
        });

        // Try reading brand from Paper API
        try {
            String brand = player.getClientBrandName();
            if (brand != null && !brand.isBlank()) {
                brandListener.processBrand(player, brand);
            }
        } catch (Throwable ignored) {}

        // Ban-evasion: exact-IP match against a previous ban fingerprint. Fast and checked on
        // every join (the fuzzy playstyle-signature check happens later, once the click buffer
        // fills - see CheckPipeline#processClick).
        if (banEvasionManager != null && config != null && config.isAnticheatEnabled() && config.isBanEvasionEnabled() && config.isBanEvasionIpCheckEnabled()) {
            String ip;
            try {
                ip = (player.getAddress() != null && player.getAddress().getAddress() != null)
                        ? player.getAddress().getAddress().getHostAddress() : null;
            } catch (Throwable t) {
                ip = null;
            }
            if (ip != null) {
                final String finalIp = ip;
                runBackground(() -> {
                    var match = banEvasionManager.findIpMatch(finalIp);
                    match.ifPresent(m -> {
                        if (!config.isAnticheatEnabled() || userDataManager.get(playerId) != data) return;
                        Map<String, Object> details = new HashMap<>();
                        details.put("bannedUsername", m.bannedUsername());
                        details.put("banReason", m.reason());
                        details.put("bannedAt", m.timestamp());
                        CheckResult result = CheckResult.flag("BanEvasion", 0.85, 2.0,
                                String.format(Locale.US, "IP совпадает с заблокированным игроком «%s»", m.bannedUsername()),
                                details);
                        if (checkPipeline != null) {
                            checkPipeline.report(player, data, result, 0.0, config.getBanEvasionIpMatchRisk());
                        } else {
                            data.adjustRisk(config.getBanEvasionIpMatchRisk());
                        }
                    });
                });
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UserData data = userDataManager.get(player.getUniqueId());

        if (data != null) {
            // Persist metrics before eviction
            // Values are read here (main thread, before eviction); only the JDBC write goes
            // off-thread so quitting never blocks the tick. onDisable saves remaining players.
            final UUID quitId = player.getUniqueId();
            final String quitName = player.getName();
            final double trust = data.getTrustScore();
            final double risk = data.getRiskIndex();
            final String brand = data.getClientBrand();
            final boolean suspect = data.isManualSuspect();
            runBackground(() -> databaseManager.savePlayerSync(quitId, quitName, trust, risk, brand, suspect));
        }

        if (spectateManager.isSpectating(player.getUniqueId())) {
            spectateManager.stopSpectating(player);
        }

        // Evict from memory and trackers
        userDataManager.remove(player.getUniqueId());
        if (lagCompensator != null) {
            lagCompensator.remove(player.getUniqueId());
        }
        if (transactionManager != null) {
            transactionManager.remove(player.getUniqueId());
        }
        if (environmentSnapshotService != null) {
            environmentSnapshotService.remove(player.getUniqueId());
        }
        if (hitboxTracker != null) {
            hitboxTracker.remove(player.getUniqueId());
        }
        if (checkPipeline != null && checkPipeline.getNpcTrapManager() != null) {
            checkPipeline.getNpcTrapManager().forgetPlayer(player.getUniqueId());
        }
        if (checkPipeline != null && checkPipeline.getAimTrackingService() != null) {
            checkPipeline.getAimTrackingService().forgetPlayer(player.getUniqueId());
        }
        if (worldInteractionListener != null) {
            worldInteractionListener.forgetPlayer(player.getUniqueId());
        }
        if (selfLearningManager != null) {
            selfLearningManager.getAutoDatasetCollector().forgetPlayer(player.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UserData data = userDataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.setInitialRotation(false);
            data.resetGcdStreak();
            data.recordTeleport();
            if (worldInteractionListener != null) worldInteractionListener.forgetPlayer(event.getPlayer().getUniqueId());
            if (hitboxTracker != null) hitboxTracker.remove(event.getPlayer().getUniqueId());
            if (environmentSnapshotService != null) environmentSnapshotService.remove(event.getPlayer().getUniqueId());
        }
    }

    /**
     * The game mode a movement check sees comes from the once-per-tick EnvironmentSnapshot, so for
     * up to one tick after a switch the checks still judge a creative/spectator flyer against the
     * survival movement model. That tick is enough for SpeedCheck's debt to cross its threshold,
     * which is how staff entering a spectate session flagged themselves for Speed. The switch
     * itself is an event, so it is recorded the instant it happens and CheckPipeline#processMovement
     * skips the packets that fall inside the gap.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        UserData data = userDataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.recordGameModeChange();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        UserData data = userDataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.setInitialRotation(false);
            data.resetGcdStreak();
            data.recordTeleport();
            if (worldInteractionListener != null) worldInteractionListener.forgetPlayer(event.getPlayer().getUniqueId());
            if (hitboxTracker != null) hitboxTracker.remove(event.getPlayer().getUniqueId());
            if (environmentSnapshotService != null) environmentSnapshotService.remove(event.getPlayer().getUniqueId());
        }
    }

    /**
     * Fires whenever the server pushes velocity onto the player - combat knockback, explosions,
     * fishing rod pulls, wind charges, elytra firework boosts, etc. Feeds UserData#recordVelocity()
     * so the movement checks' hasRecentVelocity() grace period actually has data to work with;
     * without this, every real knockback event looked identical to Fly/Speed/StepUp/InvMove
     * hacking, since nothing was ever marking "the server just applied external velocity."
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onVelocity(PlayerVelocityEvent event) {
        UserData data = userDataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.recordVelocity();
        }
    }
}
