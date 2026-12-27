package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.util.EventTrailFailure;
import net.minecraft.core.BlockPos;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Where entries are kept. Behind it stands SQLite, MySQL or PostgreSQL; the rest of the mod never knows which.
 *
 * <p>A storage that can't do a job says so: a job about recording answers "refused", one about reading fails. It never
 * answers "done" or "no entries" instead, because an admin would believe it.
 */
public interface EntryStore {

    /**
     * Connects, makes the tables ready and starts to accept entries. When this returns, the storage is ready; when it
     * throws, it isn't. An object is opened once at most, also after a failure or after {@link #close()}.
     */
    void open();

    /** Takes one entry from a recorder that can't do anything about a refusal. A refusal is counted all the same. */
    default void take(TrailEntry entry) {
        // Not List.of: a missing entry has to become a refusal, not an error in the middle of a player's action.
        tryLogAll(Collections.singletonList(entry));
    }

    boolean tryLog(TrailEntry record);

    default boolean tryLogAll(List<TrailEntry> records) {
        if (records == null || records.size() != 1) return false;
        TrailEntry record = records.get(0);
        return record != null && tryLog(record);
    }

    enum OfferResult {

        ADMITTED,

        NO_ROOM,

        REFUSED
    }

    default OfferResult tryLogAllWhenRoom(
            List<TrailEntry> records, long retainedBytes, int headroomRows, long headroomBytes) {
        return tryLogAll(records) ? OfferResult.ADMITTED : OfferResult.REFUSED;
    }

    default boolean recordRefusedWhileUnavailable(int rows) {
        return false;
    }

    default boolean hasWriteCapacityHint() {
        return isReady();
    }

    default WriteAdmissionSnapshot writeAdmissionSnapshot() {
        return WriteAdmissionSnapshot.unknown();
    }

    default WriteObservation observeWriteAdmission(Consumer<WriteAdmissionSnapshot> observer) {
        Objects.requireNonNull(observer, "observer").accept(writeAdmissionSnapshot());
        return () -> {};
    }

    @FunctionalInterface
    interface WriteObservation extends AutoCloseable {
        @Override void close();
    }

    default EventTrailFailure initializationFailure() { return null; }

    default EventTrailFailure terminalBackendAccessFailure() { return null; }

    default List<EventTrailFailure> cleanupFailures() { return List.of(); }

    default StorageMaintenanceSnapshot maintenanceSnapshot() {
        return StorageMaintenanceSnapshot.unavailable(StorageMaintenanceSnapshot.Backend.UNKNOWN, 0L);
    }

    default void afterRetentionMaintenance(long cutoff, RetentionResult result,
                                           java.util.function.BooleanSupplier idleAdmission) {
        refreshMaintenanceSnapshot(idleAdmission);
    }

    default void refreshMaintenanceSnapshot(BooleanSupplier idleAdmission) {
        Objects.requireNonNull(idleAdmission, "idleAdmission");
    }

    /**
     * What happened at one block, newest first, and at the same time the one stored later first. An empty list means
     * that nothing is logged there; if that can't be told, this throws. Waits for the database.
     *
     * @param dimension the dimension's whole ID
     * @param atMost    the most entries to return, 1 or more. To find out whether there are older ones, ask for one more
     *                  than are shown.
     */
    default List<TrailEntry> newestAt(String dimension, BlockPos block, int atMost) {
        throw new UnsupportedOperationException("This storage can't tell what happened at a block");
    }

    default OptionalLong newestTimestamp() {
        return OptionalLong.empty();
    }

    default RetentionResult deleteExpiredInSmallParts(long cutoffTimestamp) {
        throw new UnsupportedOperationException("Storage does not report retention outcomes");
    }

    default RetentionResult deleteExpiredInSmallParts(long cutoffTimestamp, BooleanSupplier mayStartBatch) {
        Objects.requireNonNull(mayStartBatch, "mayStartBatch");
        throw new UnsupportedOperationException("Storage does not support cooperative retention admission");
    }

    default RetentionResult deleteExpiredInSmallParts(long cutoffTimestamp, BooleanSupplier mayStartBatch,
                                                      RetentionPace pace) {
        Objects.requireNonNull(pace, "pace");
        return deleteExpiredInSmallParts(cutoffTimestamp, mayStartBatch);
    }

    default RetentionResult deleteExpiredIfAllowed(long cutoffTimestamp, BooleanSupplier mayStartBatch,
                                                   RetentionPace pace, Predicate<OptionalLong> mayDelete) {
        if (!mayDelete.test(newestTimestamp())) return new RetentionResult(0L, RetentionResult.Outcome.FAILED);
        return deleteExpiredInSmallParts(cutoffTimestamp, mayStartBatch, pace);
    }

    default TableShrink.Plan planShrink() {
        return TableShrink.Plan.unsupported();
    }

    default TableShrink.Result shrink(TableShrink.Plan confirmed) {
        return TableShrink.Result.notRun("this storage cannot shrink its table");
    }

    /**
     * True only while entries are accepted and questions are answered. Asked many times per tick, so an implementation
     * only looks into memory and never waits.
     */
    boolean isReady();

    /**
     * Accepts nothing more from the first moment on, stops running searches, writes what's still waiting within the time
     * limit, and lets go of everything. A second call does nothing. Never throws.
     */
    void close();
}
