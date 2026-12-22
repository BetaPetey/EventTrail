package io.github.betapetey.eventtrail.events.gadgets;

import com.direwolf20.buildinggadgets2.common.blockentities.RenderBlockBE;
import com.direwolf20.buildinggadgets2.common.blocks.RenderBlock;
import com.direwolf20.buildinggadgets2.common.events.ServerBuildList;
import com.direwolf20.buildinggadgets2.common.events.ServerTickHandler;
import com.direwolf20.buildinggadgets2.common.items.GadgetBuilding;
import com.direwolf20.buildinggadgets2.common.items.GadgetCopyPaste;
import com.direwolf20.buildinggadgets2.common.items.GadgetCutPaste;
import com.direwolf20.buildinggadgets2.common.items.GadgetDestruction;
import com.direwolf20.buildinggadgets2.common.items.GadgetExchanger;
import com.direwolf20.buildinggadgets2.util.GadgetNBT;
import com.direwolf20.buildinggadgets2.util.datatypes.StatePos;
import com.direwolf20.buildinggadgets2.util.datatypes.TagPos;
import com.google.common.hash.Funnels;
import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.block.TrackingLimitText;
import io.github.betapetey.eventtrail.events.evidence.TrackingLimitSummary;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Exact queue/member authority for BG2 1.3.9 and 21.1.1 (their ServerTickHandler, RenderBlockBE, RenderBlock and
 * ServerBuildList classes are byte-identical; no version gate runs, the hooks are admitted by the structural pre-apply
 * check); no saved actor or tool-owner fallback. GADGET-DELAYED: a queue's later members and placeholders keep the
 * admission made at the use ({@link GadgetAuditRuntime.Authority#admitted}) and the account of its UUID, so they are
 * credited after the player respawned, logged out, changed dimension or switched to spectator.
 *
 * <p>Fold 3 (the Owner's caps "A", 12-06; the lead's dbm-0408): EventTrail keeps no per-block list of a paste. It
 * follows a paste by its native list's size alone and reads each block at its placement (the queue's first node, the
 * world there, and the player BG2 passes for it). The blocks it follows are capped: {@link #MAX_MEMBERS} per paste,
 * {@link #PER_PLAYER_RETAINED_CAP} per player and {@link #TOTAL_RETAINED_CAP} in all. The caps are tested only after
 * the paste's player is proven at the use; a paste that passes one is no longer followed and gets one tracking-limit
 * summary row (through {@link TrackingLimitSummary}, credited to that proven player) plus a rate-limited server-log
 * warning, written at the end of the use's input, inside it ({@link GadgetAuditRuntime#atInputEnd}). A paste whose
 * block finds the player's placeholder ledger full ({@link GadgetAuditRuntime.Attach#LEDGER_FULL}) is dropped the same
 * way and gets the same one row and a rate-limited warning, but written at that placement (BG2 places on its own ticks:
 * no input is open), not at an input's end; the rest of that paste is summarized even if room frees up later. A proven
 * paste refused by a paste-count limit ({@link #MAX_QUEUES}, {@link #MAX_PLAYER_QUEUES}) gets no row but a
 * rate-limited server-log warning. A paste still queueing blocks when the 120 s lifetime of its use runs out
 * ({@link GadgetAuditRuntime.Authority#lifetimeEnded}) is dropped, at its next placement, at the end of that
 * placement, or by the once-a-second sweep, whichever comes first, and gets one summary row, "about N blocks" (N the
 * blocks still queued, the time limit, {@link TrackingLimitText.Limit#TIME}), credited to the player proven at the
 * use, with the same rate-limited warning, written there (no input is open). The count is an estimate, not a bound:
 * some queued blocks may be skipped, and placeholders still pending then are dropped by the ledger's own lifetime
 * test, as before. Only a paste that is otherwise intact and proven gets it (Owner, 10:02 PM and 11:20 PM 12-13:
 * "Paste time limit: A", then "about N").</p>
 */
public final class BuildingGadgetsAuditBridge {
    static final int MAX_QUEUES = 64;
    static final int MAX_PLAYER_QUEUES = 4;
    /**
     * The most blocks one followed paste may hold; past it the paste gets a summary row (the size limit). It equals
     * {@link #PER_PLAYER_RETAINED_CAP}: a single paste may use the whole of its player's allowance (the Owner's
     * 9:18 PM 12-13 answer to C-1), so the size limit trips only above it and the per-player cap trips for a player's
     * second and later pastes. EventTrail's own memory is per paste, not per block.
     */
    static final int MAX_MEMBERS = 65_536;
    /**
     * The Owner's per-player cap (caps "A"): the blocks followed at once in one player's pastes, up to
     * {@link #MAX_PLAYER_QUEUES} pastes. A paste that would take a player past it gets one summary row and one
     * warning, as the other caps do.
     */
    static final int PER_PLAYER_RETAINED_CAP = 65_536;
    /** The Owner's total cap (caps "A"): the blocks followed at once in every paste. */
    static final int TOTAL_RETAINED_CAP = 262_144;
    /** The producer name of this bridge's tracking-limit trips. */
    static final String PRODUCER = "buildinggadgets2";
    private static final Map<ServerBuildList, QueueAuthority> QUEUES = new IdentityHashMap<>();
    /** One paste-count warning per player in this many milliseconds at most (as the summary helper's warning). */
    static final long WARNING_INTERVAL_MILLIS = 60_000L;
    /** The most players whose paste-count warning gates are kept; the least recently used one is dropped past it. */
    static final int MAX_WARNING_GATES = 1_024;
    /** The paste-count warning gates by player; server thread only, as {@link #QUEUES}. */
    private static final Map<UUID, RateLimitedDiagnosticGate> PASTE_COUNT_WARNINGS =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<UUID, RateLimitedDiagnosticGate> eldest) {
                    return size() > MAX_WARNING_GATES;
                }
            };

    static {
        GadgetAuditRuntime.registerLifecycle(AdapterKey.BUILDING_GADGETS, BuildingGadgetsAuditBridge::sweep,
                QUEUES::clear, BuildingGadgetsAuditBridge::logout);
    }

    private BuildingGadgetsAuditBridge() { }

    /** Called only after the native insertion returned, including unsupported insertions. */
    public static void enqueued(UUID buildId, StatePos node, Player player) {
        ServerBuildList queue = null;
        try {
            queue = ServerTickHandler.buildMap.get(buildId);
            if (queue == null) return;
            // The proof first: no row and no cap decision for a paste whose player is not proven at this use.
            if (!(player instanceof ServerPlayer human) || GadgetAuditRuntime.currentInputActor() != human
                    || !supported(queue)) {
                QUEUES.remove(queue);
                return;
            }
            GadgetAuditRuntime.Authority input = GadgetAuditRuntime.captureInput(human, PRODUCER);
            if (input == null || queue.level != input.level() || !buildId.equals(queue.buildUUID)
                    || !human.getUUID().equals(queue.playerUUID)) {
                QUEUES.remove(queue);
                return;
            }
            int size = queue.statePosList.size();
            QueueAuthority admitted = QUEUES.get(queue);
            if (admitted == null) {
                // An already-populated foreign queue cannot acquire authority through a later append.
                if (size != 1 || queue.statePosList.getLast() != node) return;
                // The paste-count limits: the paste is not followed and gets no row, but one rate-limited warning.
                boolean serverLimit = QUEUES.size() >= MAX_QUEUES;
                if (serverLimit || queuesHeldBy(human.getUUID()) >= MAX_PLAYER_QUEUES) {
                    warnPasteCountLimit(input, serverLimit);
                    return;
                }
            } else if (!admitted.authority.operationId().equals(input.operationId())
                    || !admitted.sameFields(queue) || size != admitted.expected + 1
                    || queue.statePosList.getLast() != node) {
                QUEUES.remove(queue);
                return;
            }
            // The caps, after the proof: a paste past one is no longer followed and gets one summary row.
            TrackingLimitText.Limit passed = capPassed(size, retainedInOtherQueues(queue, null),
                    retainedInOtherQueues(queue, human.getUUID()));
            if (passed != null) {
                QUEUES.remove(queue);
                summarizeAtInputEnd(input, queue, passed);
                return;
            }
            if (admitted == null) {
                admitted = new QueueAuthority(queue, input);
                QUEUES.put(queue, admitted);
            }
            admitted.expected = size;
            admitted.originalSize = queue.originalSize;
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.enqueued", failure);
            QUEUES.remove(queue);
        }
    }

    /**
     * One placement: the queue's first node, read now (dbm-0408 "read the paste's player at each placement"); BG2
     * always places its list's first node. The player BG2 passes must be the paste's account ({@link #sameActor}; BG2
     * stops an offline player's paste at its next tick, before placing another block, so it never passes nobody), and
     * the cell's block is read here, at the placement.
     */
    public static MemberBoundary beforeMember(ServerBuildList queue, Player player) {
        QueueAuthority admitted = QUEUES.get(queue);
        if (admitted == null) return null;
        try {
            boolean intact = sameActor(admitted.authority, player) && intactPaste(queue, admitted);
            if (intact && admitted.authority.lifetimeEnded()) {
                // The 120 s lifetime ran out with blocks still queued: the paste is no longer followed and gets its
                // one summary row ("time limit"), as past a cap.
                QUEUES.remove(queue);
                summarizeLifetimeEnd(admitted.authority, queue);
                return null;
            }
            if (!intact || !admitted.authority.admitted()) {
                QUEUES.remove(queue);
                return null;
            }
            StatePos node = queue.statePosList.getFirst();
            if (node == null || node.pos == null || node.state == null) {
                QUEUES.remove(queue);
                return null;
            }
            BlockPos position = targetPosition(queue, node);
            ServerLevel level = admitted.authority.level();
            BlockState target = node.state;
            BlockState source = null;
            BlockEntity sourceEntity = null;
            GadgetAuditRuntime.Candidate candidate = null;
            if (level.hasChunkAt(position)) {
                source = level.getBlockState(position);
                sourceEntity = level.getBlockEntity(position);
                if (classify(queue.buildType, source, target) != null) {
                    candidate = GadgetAuditRuntime.prepare(admitted.authority, position);
                }
            }
            PasteData pasteData = candidate != null && queue.gadget.getItem().getClass() == GadgetCutPaste.class
                    ? PasteData.select(queue, position) : null;
            return new MemberBoundary(queue, admitted, node, position, target, source, sourceEntity, candidate,
                    queue.statePosList.size(), pasteData);
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.beforeMember", failure);
            QUEUES.remove(queue);
            return null;
        }
    }

    /**
     * Whether the paste is still exactly the one admitted at its use (the same fields and size, still the build map's
     * entry for its id, the blocks queued as counted, a supported tool). The proof of the player is separate.
     */
    private static boolean intactPaste(ServerBuildList queue, QueueAuthority admitted) {
        return admitted.sameFields(queue) && queue.originalSize == admitted.originalSize
                && ServerTickHandler.buildMap.get(admitted.buildId) == queue
                && queue.statePosList.size() == admitted.expected && admitted.expected > 0 && supported(queue);
    }

    /**
     * Whether the member just returned left the queue as counted: the placed node gone and one fewer queued, or (BUILD
     * and EXCHANGE only) the node BG2 could not place yet moved once to the end, its retry list holding the position.
     */
    private static boolean placedAsExpected(ServerBuildList queue, MemberBoundary boundary) {
        int size = queue.statePosList.size();
        if (size == boundary.beforeSize) {
            boolean retryMode = queue.buildType == ServerBuildList.BuildType.BUILD
                    || queue.buildType == ServerBuildList.BuildType.EXCHANGE;
            return retryMode && queue.statePosList.getLast() == boundary.node
                    && queue.retryList.contains(boundary.position);
        }
        return size == boundary.beforeSize - 1 && (size == 0 || queue.statePosList.getFirst() != boundary.node);
    }

    /** Successful member return is only a chance to bind a placeholder, never an audit fact. */
    public static void afterMember(MemberBoundary boundary, boolean returnedNormally) {
        if (boundary == null) return;
        ServerBuildList queue = boundary.queue;
        QueueAuthority admitted = boundary.admitted;
        try {
            if (returnedNormally && QUEUES.get(queue) == admitted && admitted.sameFields(queue)
                    && queue.originalSize == admitted.originalSize
                    && ServerTickHandler.buildMap.get(admitted.buildId) == queue && supported(queue)
                    && admitted.expected == boundary.beforeSize && placedAsExpected(queue, boundary)
                    && admitted.authority.lifetimeEnded()) {
                // The 120 s lifetime ran out while this block was being placed: the same one time-limit row as at
                // the next placement's check, for the blocks still queued. Only for a paste that is still exactly
                // the one admitted and whose placement went as counted (the checks of intactPaste and below).
                QUEUES.remove(queue);
                summarizeLifetimeEnd(admitted.authority, queue);
                return;
            }
            PasteData pasteData = boundary.pasteData;
            if (!returnedNormally || QUEUES.get(queue) != admitted || !admitted.authority.admitted()
                    || !admitted.sameFields(queue) || !supported(queue) || admitted.expected != boundary.beforeSize
                    || (pasteData != null && !pasteData.stillQueued(queue, admitted))) {
                QUEUES.remove(queue);
                return;
            }
            int size = queue.statePosList.size();
            if (size == boundary.beforeSize) {
                // BG2 moves a BUILD or EXCHANGE node it could not place yet to the end, once (its retry list).
                boolean retryMode = queue.buildType == ServerBuildList.BuildType.BUILD
                        || queue.buildType == ServerBuildList.BuildType.EXCHANGE;
                if (!retryMode || queue.statePosList.getLast() != boundary.node
                        || !queue.retryList.contains(boundary.position)) {
                    QUEUES.remove(queue);
                }
                return;
            }
            if (size != boundary.beforeSize - 1 || (size > 0 && queue.statePosList.getFirst() == boundary.node)) {
                QUEUES.remove(queue);
                return;
            }
            admitted.expected = size;
            if (boundary.candidate != null) {
                ServerLevel level = admitted.authority.level();
                BlockEntity actual = level.getBlockEntity(boundary.position);
                RenderData data = pasteData == null ? null : pasteData.renderData;
                if (actual instanceof RenderBlockBE render && actual != boundary.sourceEntity
                        && render.targetBlock == boundary.target
                        && render.sourceBlock == semanticSource(queue, boundary.source)) {
                    if (attachRender(boundary, render, data) == GadgetAuditRuntime.Attach.LEDGER_FULL) {
                        // The placeholder ledger has no room for this block's row: the paste is no longer followed
                        // and gets its one summary row, as past a cap. Rows already pending for it stay.
                        QUEUES.remove(queue);
                        summarizeLedgerOverflow(admitted.authority, queue, boundary.node);
                        return;
                    }
                }
            }
            if (size == 0) QUEUES.remove(queue);
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.afterMember", failure);
            QUEUES.remove(queue);
        }
    }

    private static GadgetAuditRuntime.Attach attachRender(MemberBoundary boundary, RenderBlockBE render, RenderData data) {
        boolean matchedAtHandoff = data == null || data.matches(render.blockEntityData);
        if (!matchedAtHandoff && !render.targetBlock.hasBlockEntity()) return GadgetAuditRuntime.Attach.REFUSED;
        // Once the handoff disagrees with the selected member, later changes cannot prove its contents.
        return GadgetAuditRuntime.attachChecked(boundary.candidate, render, render.sourceBlock, render.targetBlock,
                kind(boundary.queue), data == null ? null : () -> matchedAtHandoff && data.matches(render.blockEntityData));
    }

    /**
     * Which cap a paste growing to {@code size} blocks passes, or null within all three: its own limit
     * ({@link #MAX_MEMBERS}, the size limit), its player's followed blocks ({@link #PER_PLAYER_RETAINED_CAP}, with
     * {@code playerOtherBlocks} in that player's other pastes) and every followed block ({@link #TOTAL_RETAINED_CAP},
     * with {@code otherBlocks} in every other paste). Each cap is reached exactly and passed one over. Pure;
     * package-private for its table test.
     */
    static TrackingLimitText.Limit capPassed(int size, long otherBlocks, long playerOtherBlocks) {
        if (size > MAX_MEMBERS) return TrackingLimitText.Limit.SIZE;
        if (playerOtherBlocks + size > PER_PLAYER_RETAINED_CAP) return TrackingLimitText.Limit.PER_PLAYER;
        if (otherBlocks + size > TOTAL_RETAINED_CAP) return TrackingLimitText.Limit.SERVER_TOTAL;
        return null;
    }

    /**
     * The Owner's "never nothing" for the paste-count limits: a proven player's paste that {@link #MAX_QUEUES} or
     * {@link #MAX_PLAYER_QUEUES} refuses is not followed and gets no row, but one server-log warning, at most one a
     * minute per player (the next says how many were held back). Never throws.
     */
    private static void warnPasteCountLimit(GadgetAuditRuntime.Authority input, boolean serverLimit) {
        try {
            RateLimitedDiagnosticGate gate = PASTE_COUNT_WARNINGS.computeIfAbsent(input.player().getUUID(),
                    ignored -> new RateLimitedDiagnosticGate(WARNING_INTERVAL_MILLIS));
            gate.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(pasteCountWarning(
                    input.actor().displayName(), serverLimit, emission.suppressedSinceLastEmission())));
        } catch (RuntimeException | LinkageError ignored) {
            // A warning must never change what the bridge does.
        }
    }

    /** The paste-count warning's one line, the player's name sanitized for the log. Pure; package-private for tests. */
    static String pasteCountWarning(String player, boolean serverLimit, long heldBack) {
        return "EventTrail did not record a Building Gadgets paste by "
                + EventTrailDiagnostics.sanitizeLogValue(player, 64)
                + ": " + (serverLimit ? "the server already has " + MAX_QUEUES + " pastes placing"
                        : "that player already has " + MAX_PLAYER_QUEUES + " pastes placing")
                + "; no row was written." + (heldBack == 0L ? "" : " " + heldBack + " more since the last warning.");
    }

    /** The blocks followed in the pastes other than {@code growing}: every paste's, or only this account's. */
    private static long retainedInOtherQueues(ServerBuildList growing, UUID account) {
        long blocks = 0;
        for (var entry : QUEUES.entrySet()) {
            if (entry.getKey() == growing) continue;
            if (account != null && !account.equals(entry.getValue().authority.player().getUUID())) continue;
            blocks += entry.getValue().expected;
        }
        return blocks;
    }

    /**
     * dbm-0408 (a, b, e): the one summary row of a paste that passed a cap, written at the end of the use's input,
     * inside it, credited to the player proven at this use; its count is the paste's queued blocks then ("up to": BG2
     * may still skip some), its area theirs. More trips in one input than the runtime holds (BG2 makes one paste per
     * use) are reported to the fail-safe (a rate-limited warning), never written outside the input. No player-action
     * scope is open then (PlayerActionScopes opens none while a gadget is in hand), so the row cannot mark the area's
     * centre as already written for a scope's own row there.
     */
    private static void summarizeAtInputEnd(GadgetAuditRuntime.Authority input, ServerBuildList queue,
                                            TrackingLimitText.Limit limit) {
        UUID operation = queue.buildUUID;
        ArrayList<StatePos> nodes = queue.statePosList;
        ServerBuildList.BuildType type = queue.buildType;
        BlockPos offset = queue.lookingAt.immutable();
        Class<?> gadget = queue.gadget.getItem().getClass();
        if (!GadgetAuditRuntime.atInputEnd(input,
                () -> writeSummary(input, operation, nodes, type, offset, gadget, limit))) {
            AdapterFailSafe.report(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.summary",
                    new IllegalStateException("tracking-limit summary not accepted at the input's end"));
        }
    }

    /**
     * The one summary row of a paste whose block found the placeholder ledger full ({@link
     * TrackingLimitText.Limit#MEMORY}), with the helper's one server-log warning. It is written now, at the placement
     * (BG2 places on its own ticks, so no input of the player's is open: the same row, credited to the player proven at
     * the paste's use). Its count is the blocks the paste has not got a row for: the block just placed, whose row the
     * ledger refused, and the blocks still queued ("up to": BG2 may skip some). The caller drops the paste first, so a
     * paste writes this once; the helper's trip key backstops that. Never throws.
     */
    private static void summarizeLedgerOverflow(GadgetAuditRuntime.Authority input, ServerBuildList queue,
                                                StatePos refused) {
        UUID operation = queue.buildUUID;
        ServerBuildList.BuildType type = queue.buildType;
        BlockPos offset = queue.lookingAt.immutable();
        Class<?> gadget = queue.gadget.getItem().getClass();
        ArrayList<StatePos> nodes = new ArrayList<>(queue.statePosList.size() + 1);
        nodes.add(refused);
        nodes.addAll(queue.statePosList);
        AdapterFailSafe.run(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.ledgerSummary",
                () -> writeSummary(input, operation, nodes, type, offset, gadget, TrackingLimitText.Limit.MEMORY));
    }

    /**
     * The one summary row of a paste Building Gadgets was still placing when the 120 s lifetime of its use ran out
     * ({@link TrackingLimitText.Limit#TIME}), with the helper's rate-limited server-log warning: "about N blocks",
     * N the blocks still queued, the area theirs, credited to the player proven at the use, under the paste's own
     * trip key. Written on BG2's own tick (no input or player-action scope is open) from a placement check or the
     * sweep. Nothing for a paste with no proven actor or no block left. The caller drops the paste first, so a paste
     * writes this once. Never throws.
     */
    private static void summarizeLifetimeEnd(GadgetAuditRuntime.Authority input, ServerBuildList queue) {
        AdapterFailSafe.run(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.lifetimeSummary", () -> {
            if (input.actor() == null || queue.statePosList.isEmpty()) return;
            UUID operation = queue.buildUUID;
            ServerBuildList.BuildType type = queue.buildType;
            BlockPos offset = queue.lookingAt.immutable();
            Class<?> gadget = queue.gadget.getItem().getClass();
            ArrayList<StatePos> nodes = new ArrayList<>(queue.statePosList);
            writeSummary(input, operation, nodes, type, offset, gadget, TrackingLimitText.Limit.TIME,
                    TrackingLimitText.Bound.ABOUT);
        });
    }

    /**
     * The summary row itself, run by the input's end action. Its trip key is {@link #tripKey}: one paste trips once (it
     * is no longer followed after its trip), so a repeat of the key writes nothing.
     */
    static TrackingLimitSummary.Outcome writeSummary(GadgetAuditRuntime.Authority input, UUID operation,
                                                     ArrayList<StatePos> nodes, ServerBuildList.BuildType type,
                                                     BlockPos offset, Class<?> gadget, TrackingLimitText.Limit limit) {
        return writeSummary(input, operation, nodes, type, offset, gadget, limit, TrackingLimitText.Bound.UP_TO);
    }

    /** As above, with the count's bound: "up to" for the caps and the ledger, "about" for the lifetime. */
    static TrackingLimitSummary.Outcome writeSummary(GadgetAuditRuntime.Authority input, UUID operation,
                                                     ArrayList<StatePos> nodes, ServerBuildList.BuildType type,
                                                     BlockPos offset, Class<?> gadget, TrackingLimitText.Limit limit,
                                                     TrackingLimitText.Bound bound) {
        int count = nodes.size();
        if (count <= 0) return null;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (StatePos node : nodes) {
            BlockPos position = targetPosition(type, offset, node);
            minX = Math.min(minX, position.getX());
            minY = Math.min(minY, position.getY());
            minZ = Math.min(minZ, position.getZ());
            maxX = Math.max(maxX, position.getX());
            maxY = Math.max(maxY, position.getY());
            maxZ = Math.max(maxZ, position.getZ());
        }
        return TrackingLimitSummary.record(AdapterKey.BUILDING_GADGETS, tripKey(operation),
                input.actor(), sourceLabel(gadget), effect(type), input.level().dimension().location(),
                new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ), count, bound, limit);
    }

    /**
     * The text trip key of one paste: this bridge's producer name, a colon and the paste's own UUID. The helper keeps
     * one backstop of recent keys for every caller, so the producer part keeps this bridge's keys apart from any other
     * caller's that is also built from an operation UUID. Text only: no live object is held.
     */
    static String tripKey(UUID operation) {
        return PRODUCER + ":" + operation;
    }

    /** The fixed label of each admitted gadget (never an item's custom name). */
    static String sourceLabel(Class<?> gadget) {
        if (gadget == GadgetBuilding.class) return "Building Gadget";
        if (gadget == GadgetExchanger.class) return "Exchanging Gadget";
        if (gadget == GadgetDestruction.class) return "Destruction Gadget";
        if (gadget == GadgetCopyPaste.class) return "Copy-Paste Gadget";
        if (gadget == GadgetCutPaste.class) return "Cut-Paste Gadget";
        return "Building Gadgets 2";
    }

    /** What an admitted mode does to its blocks, as its rows say it (an exchange is a break and a place). */
    static TrackingLimitSummary.Effect effect(ServerBuildList.BuildType type) {
        return switch (type) {
            case DESTROY -> TrackingLimitSummary.Effect.BROKEN;
            case EXCHANGE -> TrackingLimitSummary.Effect.REPLACED;
            default -> TrackingLimitSummary.Effect.PLACED;
        };
    }

    private static GadgetAuditRuntime.Kind kind(ServerBuildList queue) {
        return switch (queue.buildType) {
            case DESTROY -> GadgetAuditRuntime.Kind.BREAK;
            case EXCHANGE -> GadgetAuditRuntime.Kind.REPLACE;
            default -> GadgetAuditRuntime.Kind.PLACE;
        };
    }

    private static BlockState semanticSource(ServerBuildList queue, BlockState source) {
        return queue.buildType == ServerBuildList.BuildType.BUILD ? Blocks.AIR.defaultBlockState() : source;
    }

    static GadgetAuditRuntime.Kind classify(ServerBuildList.BuildType type, BlockState source, BlockState target) {
        if (type == null || source == null || target == null || source.getBlock() instanceof RenderBlock
                || target.getBlock() instanceof RenderBlock || source.getBlock() instanceof LiquidBlock
                || target.getBlock() instanceof LiquidBlock) return null;
        return switch (type) {
            case BUILD, UNDO_DESTROY -> source.isAir() && !target.isAir() ? GadgetAuditRuntime.Kind.PLACE : null;
            case EXCHANGE -> !source.isAir() && !target.isAir() && source != target ? GadgetAuditRuntime.Kind.REPLACE : null;
            case DESTROY -> !source.isAir() && target.isAir() ? GadgetAuditRuntime.Kind.BREAK : null;
            default -> null;
        };
    }

    private static boolean supported(ServerBuildList queue) {
        return queue.level instanceof ServerLevel && queue.statePosList != null && queue.gadget != null
                && queue.lookingAt != null
                && supportsQueue(queue.gadget.getItem().getClass(), queue.buildType, queue.teData != null);
    }

    static boolean supportsQueue(Class<?> item, ServerBuildList.BuildType type, boolean hasBlockEntityData) {
        if (type == null || type == ServerBuildList.BuildType.CUT) return false;
        if (item == GadgetCutPaste.class) {
            return type == ServerBuildList.BuildType.BUILD || type == ServerBuildList.BuildType.EXCHANGE;
        }
        return !hasBlockEntityData && (item == GadgetBuilding.class || item == GadgetExchanger.class
                || item == GadgetDestruction.class || item == GadgetCopyPaste.class);
    }

    static BlockPos targetPosition(ServerBuildList queue, StatePos node) {
        return targetPosition(queue.buildType, queue.lookingAt, node);
    }

    private static BlockPos targetPosition(ServerBuildList.BuildType type, BlockPos lookingAt, StatePos node) {
        return switch (type) {
            case BUILD -> node.pos.offset(lookingAt).immutable();
            case EXCHANGE -> lookingAt.equals(GadgetNBT.nullPos)
                    ? node.pos.immutable() : node.pos.offset(lookingAt).immutable();
            default -> node.pos.immutable();
        };
    }

    /**
     * The once-a-second cleanup: a paste whose use is no longer admitted, or that BG2 no longer holds, is dropped. One
     * that is still intact when only its 120 s lifetime has run out (it usually is: the sweep reaches it within a
     * second, mostly before the next placement does) gets the same one time-limit row and warning as at a placement.
     */
    static void sweep() {
        ArrayList<Map.Entry<ServerBuildList, QueueAuthority>> lapsed = null;
        for (Iterator<Map.Entry<ServerBuildList, QueueAuthority>> each = QUEUES.entrySet().iterator(); each.hasNext(); ) {
            Map.Entry<ServerBuildList, QueueAuthority> entry = each.next();
            // Read key and value before the removal: an IdentityHashMap entry is a view of its table slot.
            ServerBuildList paste = entry.getKey();
            QueueAuthority held = entry.getValue();
            boolean removed = false;
            try {
                if (held.authority.admitted() && ServerTickHandler.buildMap.get(held.buildId) == paste) continue;
                each.remove();
                removed = true;
                if (intactPaste(paste, held) && held.authority.lifetimeEnded()) {
                    if (lapsed == null) lapsed = new ArrayList<>();
                    lapsed.add(Map.entry(paste, held));
                }
            } catch (RuntimeException | LinkageError failure) {
                AdapterFailSafe.report(AdapterKey.BUILDING_GADGETS, "bridge:BuildingGadgetsAuditBridge.sweep", failure);
                // A paste whose own test threw is not followed any further; the rest of the sweep still runs.
                if (!removed) each.remove();
            }
        }
        if (lapsed != null) {
            for (Map.Entry<ServerBuildList, QueueAuthority> entry : lapsed) {
                summarizeLifetimeEnd(entry.getValue().authority, entry.getKey());
            }
        }
    }

    /**
     * GADGET-DELAYED: whether the player BG2 passes for a member is the admitted account. BG2 passes
     * {@code PlayerList.getPlayer(queue.playerUUID)}, which is a new object after a respawn; the same UUID is the same
     * account (sameFields also pins that UUID). Null is never the admitted account.
     */
    static boolean sameActor(GadgetAuditRuntime.Authority authority, Player player) {
        return authority != null && player != null && authority.player().getUUID().equals(player.getUUID());
    }

    /** GADGET-DELAYED: the admitted queues held under this UUID, whichever player object admitted them. */
    static long queuesHeldBy(UUID player) {
        return QUEUES.values().stream().filter(q -> q.authority.player().getUUID().equals(player)).count();
    }

    private static void logout(UUID player) {
        QUEUES.values().removeIf(queue -> queue.authority.player().getUUID().equals(player));
    }

    static int retainedQueues() { return QUEUES.size(); }

    public static final class MemberBoundary {
        private final ServerBuildList queue;
        private final QueueAuthority admitted;
        private final StatePos node;
        private final BlockPos position;
        private final BlockState target, source;
        private final BlockEntity sourceEntity;
        private final GadgetAuditRuntime.Candidate candidate;
        private final int beforeSize;
        private final PasteData pasteData;

        private MemberBoundary(ServerBuildList queue, QueueAuthority admitted, StatePos node, BlockPos position,
                               BlockState target, BlockState source, BlockEntity sourceEntity,
                               GadgetAuditRuntime.Candidate candidate, int beforeSize, PasteData pasteData) {
            this.queue = queue;
            this.admitted = admitted;
            this.node = node;
            this.position = position;
            this.target = target;
            this.source = source;
            this.sourceEntity = sourceEntity;
            this.candidate = candidate;
            this.beforeSize = beforeSize;
            this.pasteData = pasteData;
        }
    }

    private record PasteData(ArrayList<TagPos> entries, RenderData renderData) {
        private boolean stillQueued(ServerBuildList queue, QueueAuthority admitted) {
            return queue.teData == entries && queue.originalSize == admitted.originalSize
                    && ServerTickHandler.buildMap.get(admitted.buildId) == queue;
        }

        private static PasteData select(ServerBuildList queue, BlockPos position) {
            var entries = queue.teData;
            if (entries != null) {
                // BG2's getTagForPos takes a world position, subtracts lookingAt, and consumes the first match.
                BlockPos relative = position.subtract(queue.lookingAt);
                for (TagPos entry : entries) {
                    if (relative.equals(entry.pos)) return new PasteData(entries, RenderData.of(entry.tag));
                }
            }
            return new PasteData(entries, RenderData.EMPTY);
        }
    }

    /** Keep identity and a fixed-size digest across ticks without retaining the native payload or the queue. */
    private record RenderData(WeakReference<CompoundTag> expected, HashCode fingerprint, boolean noData) {
        private static final RenderData EMPTY = new RenderData(null, null, true);

        private static RenderData of(CompoundTag tag) {
            return tag == null ? EMPTY : new RenderData(new WeakReference<>(tag), fingerprint(tag), tag.isEmpty());
        }

        private boolean matches(CompoundTag actual) {
            // BG2 hands a member no tag when its queued tag is empty; that same empty tag is accepted too.
            if (actual == null) return noData;
            return expected != null && expected.get() == actual && fingerprint.equals(fingerprint(actual));
        }

        private static HashCode fingerprint(CompoundTag tag) {
            // Stream into the digest so there is no serialized copy of the queued block-entity data.
            var hasher = Hashing.sha256().newHasher();
            try (var output = new DataOutputStream(Funnels.asOutputStream(hasher))) {
                tag.write(output);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not verify the Building Gadgets render data", failure);
            }
            return hasher.hash();
        }
    }

    private static final class QueueAuthority {
        private final GadgetAuditRuntime.Authority authority;
        private final UUID buildId;
        private final ArrayList<StatePos> nodes;
        private final ItemStack gadget;
        private final ServerBuildList.BuildType type;
        private final BlockPos offset;
        private final byte renderType;
        private final boolean needItems, returnItems, dropContents;
        /** The native list's size this bridge has accounted for: the blocks it follows in this paste. */
        private int expected;
        private int originalSize;

        private QueueAuthority(ServerBuildList queue, GadgetAuditRuntime.Authority authority) {
            this.authority = authority;
            buildId = queue.buildUUID;
            nodes = queue.statePosList;
            gadget = queue.gadget;
            type = queue.buildType;
            offset = queue.lookingAt.immutable();
            renderType = queue.renderType;
            needItems = queue.needItems;
            returnItems = queue.returnItems;
            dropContents = queue.dropContents;
        }

        private boolean sameFields(ServerBuildList queue) {
            return queue.level == authority.level() && authority.player().getUUID().equals(queue.playerUUID)
                    && buildId.equals(queue.buildUUID) && nodes == queue.statePosList && gadget == queue.gadget
                    && type == queue.buildType && offset.equals(queue.lookingAt) && renderType == queue.renderType
                    && needItems == queue.needItems && returnItems == queue.returnItems && dropContents == queue.dropContents;
        }
    }
}
