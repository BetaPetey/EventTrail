package io.github.betapetey.eventtrail.events.evidence;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * deathdrop-fix-01 (Owner 3:40 AM, 4:03 AM and 4:47 AM 11-28): loader-neutral evidence state for the items vanilla
 * drops through {@code Player.drop} while it closes the player's open screen, whatever closes it (a death, a
 * disconnect, a dimension change, a mod's or command's close, or a live close whose inventory cannot take everything):
 * the carried stack and whatever the menu's {@code removed()} hands back ({@code clearContainer}) that goes to the
 * ground. Each admitted toss the close itself makes is a plain drop by that player,
 * like any other drop: the same evidence object an explicit discard commits, so the same ITEM_DROP row (no cause
 * marker, no source field, no row-format or display-text change), with no list of causes.
 *
 * <p>Unlike {@link ItemDropAuditSession}, one close may toss many stacks, and no stack is expected in advance. Each toss
 * is decided on its own: an empty one (clearContainer hands every slot over, empty ones included, and CommonHooks
 * spawns nothing for them) is no toss; one that is not this player's, or whose entity is canceled, not admitted to the
 * world or in another dimension records nothing and is counted, and the others still count. Candidates are paired with
 * their observations as a stack, because CommonHooks' wrapper is call-structured: a listener that tosses again inside a
 * toss is observed before the outer toss ends. An explicit discard that begins inside the window (the nesting rule)
 * invalidates the whole window. Nothing is committed until the enclosing close returns normally.</p>
 *
 * <p>fu324-dropwin-01: the window's rows are only the tosses the closing code itself makes, the ones that begin while
 * no other toss of the window is open. Player.drop goes straight to CommonHooks, and CommonHooks never tosses again
 * itself, so a toss that begins inside another toss was started by something reacting to that toss (an ItemTossEvent
 * listener tossing another stack, a spill a listener causes), not by the close. It is refused and counted whatever its
 * stack, and the outer toss is decided on its own as before.</p>
 */
public final class ForcedCloseDropAuditSession {
    private final long timestamp;
    private final ActorProvenance actor;
    private final ResourceLocation inputDimension;
    private final boolean openedInCommand;
    private final Deque<Candidate> openCandidates = new ArrayDeque<>();
    private final List<CommittedItemDropEvidence> committed = new ArrayList<>();

    private int refusedTosses;
    private boolean invalid;
    private boolean closed;
    private Completion terminalCompletion;

    public ForcedCloseDropAuditSession(
            long timestamp,
            ActorProvenance actor,
            ResourceLocation inputDimension) {
        this(timestamp, actor, inputDimension, false);
    }

    /** {@code openedInCommand}: a command was already running as the window opened. */
    public ForcedCloseDropAuditSession(
            long timestamp,
            ActorProvenance actor,
            ResourceLocation inputDimension,
            boolean openedInCommand) {
        this.openedInCommand = openedInCommand;
        if (timestamp < 0L) {
            throw new IllegalArgumentException("timestamp must not be negative");
        }
        this.timestamp = timestamp;
        this.actor = Objects.requireNonNull(actor, "actor");
        if (actor.playerId() == null || actor.causality() != ActorProvenance.Causality.DIRECT) {
            throw new IllegalArgumentException("item-drop sessions require a direct player actor");
        }
        this.inputDimension = Objects.requireNonNull(inputDimension, "inputDimension");
    }

    public ActorProvenance actor() {
        return actor;
    }

    public ResourceLocation inputDimension() {
        return inputDimension;
    }

    public boolean openedInCommand() {
        return openedInCommand;
    }

    /**
     * The exact stack entering CommonHooks for one toss, before any listener can change it. Returns whether the toss
     * can still become a row. A toss that begins while another toss of this window is open is nested: it can never
     * become a row.
     */
    public boolean acceptCandidate(ActorProvenance candidateActor, ItemStack candidateStack) {
        if (closed || invalid) return false;
        boolean empty = candidateStack == null || candidateStack.isEmpty();
        boolean ours = actor.equals(candidateActor);
        boolean nested = !openCandidates.isEmpty();
        openCandidates.push(new Candidate(empty, ours, nested));
        return !empty && ours && !nested;
    }

    /**
     * The post-hook observation of the innermost open toss. The platform adapter has already decided whether the exact
     * entity is registered in the world. Returns whether this toss produced evidence.
     */
    public boolean observe(
            ActorProvenance observedActor,
            UUID itemEntityId,
            ResourceLocation admittedDimension,
            BlockPos admittedPosition,
            ItemStack admittedStack,
            boolean admitted) {
        if (closed || invalid) return false;
        Candidate candidate = openCandidates.poll();
        if (candidate == null) {
            // An observation with no candidate cannot be paired with any toss of this window.
            refusedTosses++;
            return false;
        }
        if (candidate.empty() && itemEntityId == null) {
            return false; // An empty slot: CommonHooks spawned nothing, so there was no toss.
        }
        if (candidate.empty()
                || !candidate.ours()
                || candidate.nested()
                || !actor.equals(observedActor)
                || !admitted
                || itemEntityId == null
                || admittedDimension == null
                || !inputDimension.equals(admittedDimension)
                || admittedPosition == null
                || admittedStack == null
                || admittedStack.isEmpty()) {
            refusedTosses++;
            return false;
        }
        committed.add(new CommittedItemDropEvidence(
                timestamp,
                UUID.randomUUID(),
                itemEntityId,
                actor,
                admittedDimension,
                admittedPosition.immutable(),
                admittedStack.copy()));
        return true;
    }

    /**
     * fu324-dropwin-01: the innermost open toss threw inside CommonHooks and will never be observed. It is closed now,
     * refused and counted, so a toss that comes after it is not taken for one nested inside it.
     */
    public void tossFailed() {
        if (closed || invalid) return;
        openCandidates.poll();
        refusedTosses++;
    }

    /** Whether the open window holds at least one admitted toss (the only case that needs the capture gate). */
    public boolean hasEvidence() {
        return !closed && !invalid && !committed.isEmpty();
    }

    /** An explicit discard began inside this window: one input cannot identify these drops, so none is recorded. */
    public void rejectNestedOperation() {
        invalid = true;
        committed.clear();
    }

    /** Closes the window and emits its evidence in toss order (none when the window is invalid or did not end well). */
    public Completion complete(
            boolean operationCompletedNormally,
            ActorProvenance completingActor,
            ResourceLocation completingDimension) {
        if (closed) return terminalCompletion;
        if (invalid) return close(ItemDropAuditSession.RejectionReason.NESTED_OR_MULTIPLE_OBSERVATION);
        if (!operationCompletedNormally) return close(ItemDropAuditSession.RejectionReason.OPERATION_FAILED);
        if (!actor.equals(completingActor)) return close(ItemDropAuditSession.RejectionReason.ACTOR_MISMATCH);
        if (!inputDimension.equals(completingDimension)) {
            return close(ItemDropAuditSession.RejectionReason.DIMENSION_MISMATCH);
        }
        terminalCompletion = new Completion(List.copyOf(committed), refusedTosses,
                ItemDropAuditSession.RejectionReason.NONE);
        closed = true;
        committed.clear();
        openCandidates.clear();
        return terminalCompletion;
    }

    public Completion abort() {
        if (closed) return terminalCompletion;
        return close(ItemDropAuditSession.RejectionReason.OPERATION_FAILED);
    }

    private Completion close(ItemDropAuditSession.RejectionReason reason) {
        closed = true;
        committed.clear();
        openCandidates.clear();
        terminalCompletion = new Completion(List.of(), refusedTosses, reason);
        return terminalCompletion;
    }

    private record Candidate(boolean empty, boolean ours, boolean nested) {
    }

    /**
     * The window's outcome: every admitted toss in order (empty unless the reason is NONE), and the tosses refused one
     * by one.
     */
    public record Completion(
            List<CommittedItemDropEvidence> evidence,
            int refusedTosses,
            ItemDropAuditSession.RejectionReason rejectionReason) {
        public Completion {
            evidence = List.copyOf(Objects.requireNonNull(evidence, "evidence"));
            rejectionReason = Objects.requireNonNull(rejectionReason, "rejectionReason");
            if (refusedTosses < 0) throw new IllegalArgumentException("refusedTosses must not be negative");
            if (rejectionReason != ItemDropAuditSession.RejectionReason.NONE && !evidence.isEmpty()) {
                throw new IllegalArgumentException("a refused window carries no evidence");
            }
        }
    }
}
