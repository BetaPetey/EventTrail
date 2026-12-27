package io.github.betapetey.eventtrail.core;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.storage.EntryStore;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one door between the code that notices what players do and the code that stores it.
 *
 * <p>It knows nothing itself: whether EventTrail runs, where entries go and what was lost, all of that stands in the
 * runtime behind it. So nobody can meet a door that's out of date.
 */
public final class RecordingGate {
    private static final Logger LOG = LoggerFactory.getLogger("EventTrail");
    private static final long NANOS_BETWEEN_WARNINGS = Duration.ofMinutes(10).toNanos();

    // The class loader makes this once, and complete, however many threads ask first. The settings aren't read yet at that
    // moment, so the runtime gets a way to ask for the days and not the days.
    private static final RecordingGate ONLY =
            new RecordingGate(EventTrailRuntimeCoordinator.production(() -> EventTrailConfig.RETENTION_DAYS.get()));

    private final EventTrailRuntimeCoordinator coordinator;
    private final AtomicBoolean warnedOfMissingEntry = new AtomicBoolean();
    private final AtomicLong nextErrorWarning = new AtomicLong(System.nanoTime());

    /** Only for this class and for tests; everybody else uses {@link #get()}. */
    RecordingGate(EventTrailRuntimeCoordinator coordinator) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    public static RecordingGate get() {
        return ONLY;
    }

    public EventTrailRuntimeCoordinator.StartResult start(Path eventTrailDirectory) {
        return coordinator.start(eventTrailDirectory);
    }

    /** Hands in one entry for a recorder that can't do anything about a refusal. Never throws. */
    public void take(TrailEntry entry) {
        try {
            tryLog(entry);
        } catch (RuntimeException | LinkageError failure) {
            // This runs in the middle of a player's action, which has to go on whatever is wrong with the log.
            coordinator.countDroppedCaptures(1);
            warnOfError(failure);
        }
    }

    public boolean tryLog(TrailEntry record) {
        PlayerActionScopes.noteWritten(record);
        if (record == null) return refuseMissingEntry();
        return coordinator.tryLog(record);
    }

    public boolean tryLogAll(List<TrailEntry> records) {
        PlayerActionScopes.noteWritten(records);
        if (records == null) return refuseMissingEntry();
        return coordinator.tryLogAll(records);
    }

    public EntryStore.OfferResult tryLogAllWhenRoom(
            List<TrailEntry> records, long retainedBytes, int headroomRows, long headroomBytes) {
        PlayerActionScopes.noteWritten(records);
        return coordinator.tryLogAllWhenRoom(records, retainedBytes, headroomRows, headroomBytes);
    }

    public ExplosionPartLossCounter explosionPartLosses() {
        return coordinator.explosionPartLosses();
    }

    public boolean canAcceptAuditWrite() {
        return coordinator.canAcceptAuditWrite();
    }

    /** The storage for searches and the status, or null while EventTrail isn't running, starts or stops. */
    public EntryStore storage() {
        return coordinator.storage();
    }

    /** True only if EventTrail runs and its storage says right now that it's ready. */
    public boolean isReady() {
        return coordinator.isReady();
    }

    public boolean admitCapture() {
        return coordinator.admitCapture();
    }

    public boolean admitCaptureWithWriteCapacity() {
        return coordinator.admitCaptureWithWriteCapacity();
    }

    public void countDroppedCaptures(int dropped) {
        coordinator.countDroppedCaptures(dropped);
    }

    public long skippedCaptureAttempts() {
        return coordinator.skippedCaptureAttempts();
    }

    public EventTrailLifecycleState getLifecycleState() {
        return coordinator.state();
    }

    public String getBackendName() {
        return coordinator.backendName();
    }

    public RecordingSnapshot recordingSnapshot() {
        return coordinator.recordingSnapshot();
    }

    public long notReadyRefusedRows() {
        return coordinator.notReadyRefusedRows();
    }

    public boolean isCurrentRecordingSuccess(EventTrailRuntimeCoordinator.StartResult result) {
        return coordinator.isCurrentRecordingSuccess(result);
    }

    public void clearPlayerRuntimeState(UUID playerId) {
        coordinator.clearPlayerState(playerId);
    }

    public void bindServer(MinecraftServer server) { coordinator.bindServer(server); }
    public void playerLoggedIn(MinecraftServer server, UUID playerId) {
        coordinator.playerLoggedIn(server, playerId);
    }
    public void serverTick(MinecraftServer server) { coordinator.serverTick(server); }
    public void retentionPlayersChanged(MinecraftServer server, int humanPlayers) {
        coordinator.retentionPlayersChanged(server, humanPlayers);
    }
    public void serverStarted(MinecraftServer server, int humanPlayers) {
        coordinator.serverStarted(server, humanPlayers);
    }

    /** Ends recording and closes the storage. Waits for it. The second call at the very end of a stop does no harm. */
    public void stop() {
        coordinator.stop();
    }

    private boolean refuseMissingEntry() {
        coordinator.countDroppedCaptures(1);
        if (warnedOfMissingEntry.compareAndSet(false, true)) {
            LOG.warn("EventTrail couldn't log something because a part of the mod handed in nothing. This is a mistake "
                    + "in EventTrail; please report it. It's shown only once, but every case is counted.");
        }
        return false;
    }

    private void warnOfError(Throwable failure) {
        long now = System.nanoTime();
        long next = nextErrorWarning.get();
        if (now - next < 0L || !nextErrorWarning.compareAndSet(next, now + NANOS_BETWEEN_WARNINGS)) return;
        LOG.warn("EventTrail couldn't log something because of a mistake in EventTrail ({}). The game isn't affected. "
                        + "Please report it. This is shown at most every 10 minutes, but every case is counted.",
                EventTrailDiagnostics.safeFailureSummary(failure));
    }
}
