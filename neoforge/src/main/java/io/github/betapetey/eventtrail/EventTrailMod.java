package io.github.betapetey.eventtrail;

import io.github.betapetey.eventtrail.adapters.hooks.DedicatedServerGate;
import io.github.betapetey.eventtrail.commands.BlockInspector;
import io.github.betapetey.eventtrail.commands.EventTrailCommands;
import io.github.betapetey.eventtrail.commands.PurgeConsoleRoute;
import io.github.betapetey.eventtrail.core.OwnWorldFolder;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.PlacedBlockListener;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ExplosionPartPublisher;
import io.github.betapetey.eventtrail.events.parts.PartRemovalItemCollector;
import io.github.betapetey.eventtrail.events.platform.CommandCreditGuard;
import io.github.betapetey.eventtrail.events.platform.OwnActionCreditGuard;
import io.github.betapetey.eventtrail.events.platform.ScopeLeakSweeper;
import io.github.betapetey.eventtrail.inventory.graves.GraveTakes;
import io.github.betapetey.eventtrail.inventory.graves.OriginJoinListener;
import io.github.betapetey.eventtrail.permissions.EventTrailPermissions;
import io.github.betapetey.eventtrail.storage.JdbcShutdownDiagnostics;
import io.github.betapetey.eventtrail.storage.SqliteFileLog;
import io.github.betapetey.eventtrail.storage.EntryStore;
import io.github.betapetey.eventtrail.storage.AbstractJdbcStorage;
import io.github.betapetey.eventtrail.storage.AdvancedLogStorage;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** NeoForge bindings for the lifecycle-owned EventTrail runtime. */
@Mod(EventTrailMod.MOD_ID)
public final class EventTrailMod {
    public static final String MOD_ID = EventTrailIds.MOD_ID;
    private static final Logger LOGGER = LogManager.getLogger(MOD_ID);

    /**
     * The kind of database follows at once. Programs read this line in the server's log, and {@link #logStopped()}'s:
     * GitHub's test on an ARM machine and our test scripts. Like the name of a setting, their words never change.
     */
    static final String READY_LINE = "EventTrail runtime is READY using ";

    /**
     * Dedicated servers only (Owner 5:51 PM 12-02, Part B): FML hands the constructor the side it launched. On a game
     * client, which is also where a single-player or LAN world runs, EventTrail writes one log line and does nothing
     * else: no configuration, storage, listeners or commands. On a dedicated server, {@link #start()} runs as before.
     */
    public EventTrailMod(Dist dist) {
        DedicatedServerGate.startOnDedicatedServer(dist, EventTrailMod::start, LOGGER::info);
    }

    private static void start() {
        io.github.betapetey.eventtrail.events.platform.NeoForgeAuditLocations.initialize();
        JdbcShutdownDiagnostics.initialize();
        EventTrailConfig.readSettings(FMLPaths.CONFIGDIR.get().resolve(EventTrailConfig.CONFIG_FILE_NAME));
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, EventTrailMod::addCommands);
        // Purge and shrink are in no player's command tree; the console's and RCON's input reaches them here.
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, CommandEvent.class, PurgeConsoleRoute::onCommand);
        NeoForge.EVENT_BUS.addListener(EventTrailPermissions::onGatherPermissionNodes);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::onPlayerLogout);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::onPlayerLogin);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, EventTrailMod::onRetentionPlayerLogin);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, EventTrailMod::onRetentionPlayerLogout);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::eachTick);
        // Kill credit B (design-05c 3.2.5 rule 4): left-over kill-credit tracking is cleared and counted each tick.
        NeoForge.EVENT_BUS.addListener(ScopeLeakSweeper::onServerTickPre);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::beginRecording);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::serverIsUp);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::endRecording);
        NeoForge.EVENT_BUS.addListener(EventTrailMod::onServerStopped);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, PartRemovalItemCollector::onEntityJoin);
        // Graves (design r6, 1.6.4 and 3.1): window joins, cancelled ones included; deferred entries cleared.
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, EntityJoinLevelEvent.class,
                OriginJoinListener::onEntityJoin);
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, PlayerEvent.PlayerLoggedOutEvent.class,
                event -> GraveTakes.onPlayerLogout(event.getEntity().getUUID()));
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ServerStoppedEvent.class,
                event -> GraveTakes.onServerStopped());
        io.github.betapetey.eventtrail.events.platform.PlayerActionScopes.register(NeoForge.EVENT_BUS);
        io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence.register(NeoForge.EVENT_BUS);
        io.github.betapetey.eventtrail.events.platform.NeoForgeItemPickupAuditBridge.register(NeoForge.EVENT_BUS);
        NeoForge.EVENT_BUS.register(PlacedBlockListener.class);
        NeoForge.EVENT_BUS.register(BlockInspector.class);
    }

    /** At the start and after every {@code /reload}. A root command that another mod has taken ends in an exception. */
    private static void addCommands(RegisterCommandsEvent event) {
        EventTrailCommands.register(event.getDispatcher());
        LOGGER.info("EventTrail's commands are ready.");
    }

    /** Nobody can join yet. The order of the steps matters. */
    private static void beginRecording(ServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        var eventTrail = RecordingGate.get();
        startOrPassOn(() -> {
            // NeoForge has just chosen its permission part. Until EventTrail follows, every player is refused.
            EventTrailPermissions.selectForServerStart();

            // Before anything is recorded: several servers can run one after the other in one process, and nothing of
            // an earlier one may show up in this one's warnings or entries.
            CommandCreditGuard.resetAtServerStart();
            OwnActionCreditGuard.resetAtServerStart();
            ExplosionPartPublisher.production().beginRun();

            // The clean-up of old entries begins with the start and has to know whether anybody is on.
            eventTrail.bindServer(server);
            eventTrail.retentionPlayersChanged(server,
                    recognizedHumanCount(server.getPlayerList().getPlayers(), null, null));
        },
        () -> eventTrail.start(server.getWorldPath(LevelResource.ROOT).resolve("eventtrail")),
        eventTrail::isCurrentRecordingSuccess,
        result -> {
            logReady(result.backendName(), eventTrail.storage());
            markFolder(eventTrail.storage(), server.getWorldPath(LevelResource.ROOT).resolve("eventtrail"),
                    EventTrailConfig.configFolder(), LOGGER::info, LOGGER::warn);
        });
    }

    /**
     * Two kinds of failure. One that's known, such as a database that can't be reached, comes back as a result: the
     * server goes on, and other code tells the operators that nothing is recorded. An error that nobody expected isn't
     * caught here and stops the server's start. Otherwise it would run without a log, and only one line would say so.
     */
    static <R> void startOrPassOn(
            Runnable prepare, Supplier<R> start, Predicate<R> isRecording, Consumer<R> tellReady) {
        prepare.run();
        R result = start.get();
        // Asked only now, because something may have stopped it again.
        if (isRecording.test(result)) tellReady.accept(result);
    }

    /** Gives the folder its ID and its line in the list. Not if files in it stayed closed: the next start would open them. */
    static void markFolder(EntryStore storage, Path worldFolder, Path configFolder, Consumer<String> info, Consumer<String> warn) {
        if (!(storage instanceof AbstractJdbcStorage running) || running.folderIsUnknown()) return;
        // SQLite's folder can be a link, and the log lies where it leads.
        Path folder = running instanceof SqliteFileLog sqlite ? sqlite.bookFile().getParent() : worldFolder;
        OwnWorldFolder.mark(folder, configFolder, info, warn, running.nextStartWithoutMark());
    }

    private static void serverIsUp(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        RecordingGate.get().serverStarted(server,
                recognizedHumanCount(server.getPlayerList().getPlayers(), null, null));
    }

    /** For the stop: Minecraft still has to save its worlds, whatever is wrong with EventTrail. */
    static void containErrors(String trouble, Runnable step, Consumer<String> logError) {
        try {
            step.run();
        } catch (RuntimeException | LinkageError failure) {
            // Only the safe summary: a database's own message can hold its address or user.
            logError.accept(trouble + " (" + EventTrailDiagnostics.safeFailureSummary(failure) + ")");
        }
    }

    private static void logReady(String database, EntryStore storage) {
        boolean inWorldFolder = storage instanceof SqliteFileLog;
        String serverId = !inWorldFolder && storage instanceof AdvancedLogStorage shared ? shared.getServerId() : null;
        readyLines(database, inWorldFolder, serverId).forEach(LOGGER::info);
    }

    /** @param serverId this server's ID in an outside database, or null */
    static List<String> readyLines(String database, boolean inWorldFolder, String serverId) {
        String ready = READY_LINE + database;
        if (inWorldFolder) return List.of(ready, "Its entries are stored in this world's own folder.");
        if (serverId == null) return List.of(ready);
        // An admin types the ID, so it must not be able to break or fake a log line.
        return List.of(ready, "This server's ID in the shared database: " + EventTrailDiagnostics.sanitizeLogValue(
                serverId, EventTrailConfig.MAX_EXTERNAL_SERVER_ID_LENGTH));
    }

    /** The players are still there and the worlds aren't saved yet. */
    private static void endRecording(ServerStoppingEvent event) {
        // A kill after the last tick, while its entry can still reach storage.
        io.github.betapetey.eventtrail.events.platform.CountedKills.tick();
        stopInOrder(
                () -> ExplosionPartPublisher.production().stopPass(),
                () -> RecordingGate.get().stop(),
                EventTrailMod::logStopped,
                LOGGER::error);
    }

    /** Programs read this line and one of our scripts looks for this very call, so it stays as it is; see {@link #READY_LINE}. */
    private static void logStopped() {
        LOGGER.info("EventTrail runtime stopped");
    }

    /**
     * The waiting parts of explosions go first, while they can still reach the storage. A failure there must not keep
     * EventTrail from writing down the rest. Admins read the last line as "now it's finished with its files".
     */
    static void stopInOrder(Runnable storeWaitingParts, Runnable stopEventTrail,
            Runnable tellStopped, Consumer<String> logError) {
        containErrors("EventTrail couldn't store the last parts of big explosions.", storeWaitingParts, logError);
        containErrors("EventTrail failed while it was stopping.", () -> {
            stopEventTrail.run();
            tellStopped.run();
        }, logError);
    }

    private static void onServerStopped(ServerStoppedEvent event) {
        // Explosion split (Advisor M-2): anything still waiting is dropped and counted before the repeated stop.
        ExplosionPartPublisher.production().endRun();
        // Defensive repeat for abnormal stop paths; coordinator stop is idempotent.
        RecordingGate.get().stop();
        RecordingGate.get().bindServer(null);
        EventTrailPermissions.clearSelection();
        // Again after the players were removed and the worlds saved (after the stop above), so a name looked up on
        // that path is not kept past the stop.
        DisplayNameResolver.clearRuntimeState();
    }

    private static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            RecordingGate.get().playerLoggedIn(player.getServer(), player.getUUID());
        }
    }

    private static void onRetentionPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            MinecraftServer server = player.getServer();
            if (server != null) {
                RecordingGate.get().retentionPlayersChanged(server,
                        recognizedHumanCount(server.getPlayerList().getPlayers(), player, null));
            }
        }
    }

    private static void eachTick(ServerTickEvent.Post event) {
        io.github.betapetey.eventtrail.events.spells.ArsSpellAuditRuntime.tick(event.getServer());
        io.github.betapetey.eventtrail.events.spells.IronsSpellAuditRuntime.tick(event.getServer());
        io.github.betapetey.eventtrail.events.gadgets.GadgetAuditRuntime.tick(event.getServer());
        // Kills that the game counted without die(): certain now, at the end of the tick, or never.
        io.github.betapetey.eventtrail.events.platform.CountedKills.tick();
        // Explosion split: one drain pass per tick; contains every Throwable but a VirtualMachineError (M-5 a).
        ExplosionPartPublisher.production().tick();
        RecordingGate.get().retentionPlayersChanged(event.getServer(),
                recognizedHumanCount(event.getServer().getPlayerList().getPlayers(), null, null));
        RecordingGate.get().serverTick(event.getServer());
    }

    private static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        // deathdrop-fix-01 (Owner 3:40 AM 11-28, item 3): vanilla fires this event before it closes the leaving
        // player's open screen, and the cleanup below removes the container session; a take still on the cursor is
        // published first, so it is not lost when the close drops the cursor.
        if (event.getEntity() instanceof ServerPlayer player && ownsPlayerState(player)) {
            UniversalContainerTracker.publishHeldTakeBeforeForcedClose(player);
        }
        playerLeft(event.getEntity(), EventTrailMod::clearPlayerRuntimeState);
    }

    /**
     * GF-FAKEPLAYER-ID (B52): the single guarded entry to per-UUID cleanup. A fake's logout carrying a real player's
     * UUID must not clear that player's sessions and spell or gadget state, so state is cleared only when
     * {@link #ownsPlayerState} holds.
     */
    static void playerLeft(Player leaving, Consumer<UUID> clear) {
        if (ownsPlayerState(leaving)) clear.accept(leaving.getUUID());
    }

    /**
     * GF-FAKEPLAYER-ID (B52): the leaving entity owns the per-UUID state only when it is not a FakePlayer and the
     * server's PlayerList holds nothing, or this same object, under its UUID (vanilla's own identity check on
     * removal). No server, no list, or any failure: false, and nothing is cleared.
     */
    static boolean ownsPlayerState(Player leaving) {
        try {
            if (!(leaving instanceof ServerPlayer player) || PlacedBlockListener.isMachine(player)) return false;
            MinecraftServer server = player.server;
            if (server == null || server.getPlayerList() == null) return false;
            ServerPlayer listed = server.getPlayerList().getPlayer(player.getUUID());
            return listed == null || listed == player;
        } catch (RuntimeException | LinkageError unreadable) {
            return false;
        }
    }

    private static void onRetentionPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && player.getServer() != null) {
            MinecraftServer server = player.getServer();
            // NeoForge's logout signal can precede PlayerList removal.
            // GF-FAKEPLAYER-ID (B52): a leaving entity that does not own the UUID's state is not a human leaving.
            RecordingGate.get().retentionPlayersChanged(server,
                    recognizedHumanCount(server.getPlayerList().getPlayers(), null, departingHuman(player)));
        }
    }

    /** GF-FAKEPLAYER-ID (B52): the departing argument of {@link #recognizedHumanCount}: null for a non-owner. */
    static Player departingHuman(Player leaving) {
        return ownsPlayerState(leaving) ? leaving : null;
    }

    static int recognizedHumanCount(Iterable<? extends Player> players, Player arriving, Player departing) {
        int count = 0;
        boolean arrivingPresent = false;
        for (Player player : players) {
            arrivingPresent |= player == arriving;
            if (player != null && player != departing && !PlacedBlockListener.isMachine(player)) count++;
        }
        if (arriving != null && arriving != departing && !arrivingPresent
                && !PlacedBlockListener.isMachine(arriving)) count++;
        return count;
    }

    static void clearPlayerRuntimeState(UUID playerId) {
        RecordingGate.get().clearPlayerRuntimeState(playerId);
    }

}
