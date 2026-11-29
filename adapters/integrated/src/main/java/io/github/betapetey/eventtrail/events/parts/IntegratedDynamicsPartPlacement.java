package io.github.betapetey.eventtrail.events.parts;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.cyclops.integrateddynamics.api.part.IPartType;
import org.cyclops.integrateddynamics.core.blockentity.BlockEntityMultipartTicking;
import org.cyclops.integrateddynamics.core.item.ItemPart;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * SA-integrated-parts (build-plan :1796, Owner Q24's rule for parts): an Integrated Dynamics part put onto a cable
 * that is already there is a deposit of the part item into that block, the mirror of the part reader's removal rows
 * (key {@code PARTS_INTEGRATED_DYNAMICS_PLACE}, hook {@code IntegratedPartPlacementMixin} around
 * {@code ItemPart.useOn}).
 *
 * <p>{@code ItemPart.useOn} (javap of Integrated Dynamics 1.35.0 and 1.38.2) adds a part on one of three paths: onto
 * the clicked block's free clicked face (A); onto a new cable it places in front of the clicked face, then made a fake
 * cable that holds only the part (B: a new block, the first part, whose place row the existing place path writes, so
 * this driver writes nothing for it); or onto the opposite face of a cable already in front of the clicked face (C).
 * Paths A and C shrink the hand by one unless the player is in creative mode.</p>
 *
 * <p>The rule, narrowly: the part sides of the multi-part block entities at the clicked position and in front of the
 * clicked face are read before and after the mod's call; a row is written only when exactly one side was filled, by a
 * part of the used item's own kind, nothing else changed there, the same block entity objects stand and the hand
 * changed by exactly what the mod's own rule takes (one, none in creative mode). No new side: nothing (a refused
 * placement, path B, any other use). Anything else: no row, one count ({@value #UNEXPLAINED}), never a wrong row.</p>
 *
 * <p>The mod's call runs exactly once, through {@link HookGuard.Original}; off the server thread, for anything that
 * is not a live, real player, inside a running command (FU-058; after the call the bridge asks again) or for a hand
 * stack of another item only the mod's call runs. A command that starts and returns inside the mod's call (FU-058b:
 * the command runner's entry count changed across the call) writes no row: a new side is counted once
 * ({@code in-command}), no new side is silent.</p>
 */
public final class IntegratedDynamicsPartPlacement {
    /** The placement rows' provider id, row data frozen once shipped. */
    public static final String PROVIDER_ID = "integrateddynamics-part-placement";
    /** A new side was seen that the rule does not explain: no row, one count. */
    static final String UNEXPLAINED = "placement-unexplained";

    private IntegratedDynamicsPartPlacement() {
    }

    /** The body of the placement hook: reads before, the mod's call once, the decision and the row after. */
    public static void around(AdapterKey key, String site, HookGuard.Original<?> once, Object item,
                              UseOnContext context) {
        Level level = context == null ? null : context.getLevel();
        Player player = context == null ? null : context.getPlayer();
        if (!(item instanceof ItemPart<?, ?> part) || !(level instanceof ServerLevel serverLevel)
                || !serverLevel.getServer().isSameThread() || !(player instanceof ServerPlayer serverPlayer)
                || !sameLevel(serverLevel, serverPlayer.serverLevel())
                || !PartRemovalAuditBridge.liveActor(serverPlayer)
                || CommandPresence.inCommand()) {
            once.call();
            return;
        }
        // The stack ItemPart.useOn itself takes from: the player's own hand, not the context's copy.
        ItemStack held = serverPlayer.getItemInHand(context.getHand());
        if (held.getItem() != part) {
            once.call();
            return;
        }
        ItemStack deposited = held.copyWithCount(1);
        int countBefore = held.getCount();
        boolean creative = serverPlayer.isCreative();
        BlockPos clicked = context.getClickedPos().immutable();
        Direction face = context.getClickedFace();
        List<Watched> watched = new ArrayList<>(2);
        Watched.readInto(watched, serverLevel, clicked);
        if (face != null) Watched.readInto(watched, serverLevel, clicked.relative(face).immutable());
        long commandEntries = CommandEntryCount.count();
        once.call();
        boolean commandRan = commandRan(commandEntries, CommandEntryCount.count());

        List<Seen> seen = new ArrayList<>(watched.size());
        for (Watched before : watched) {
            BlockEntity now = serverLevel.getBlockEntity(before.position());
            seen.add(new Seen(now == before.blockEntity(), before.parts(), partsOf(now)));
        }
        Decision decision = decide(seen, part.getPart(), countBefore, held.getCount(), creative);
        if (commandRan) {
            // FU-058b: a command ran inside the mod's call: no row; a new side is counted once, no new side is silent.
            if (decision.verdict() != Verdict.NONE) {
                AdapterFailSafe.invalid(key, site, PartRemovalAuditBridge.COMMAND_RAN);
            }
            return;
        }
        if (decision.verdict() == Verdict.UNEXPLAINED) {
            AdapterFailSafe.invalid(key, site, UNEXPLAINED);
        } else if (decision.verdict() == Verdict.WRITE) {
            PartRemovalAuditBridge.recordPlacement(key, PROVIDER_ID, serverPlayer,
                    watched.get(decision.placedAt()).position(), deposited);
        }
    }

    /**
     * FU-058b, on plain values: the command runner was entered during the mod's call (its entry count, read right
     * before and right after the call, changed), so whatever the call did may be a command's work.
     */
    static boolean commandRan(long entriesBefore, long entriesAfter) {
        return entriesAfter != entriesBefore;
    }

    /**
     * MINOR-2 (own check): the level the mod's call works in is the player's own level, the one the row's frame,
     * preimage and location are read from. Compared by identity; a null on either side is never the same level.
     */
    static boolean sameLevel(Object contextLevel, Object playerLevel) {
        return contextLevel != null && contextLevel == playerLevel;
    }

    /**
     * One watched position after the mod's call, on plain values: whether the same block entity object still stands
     * there, and its part sides before and after the call (each side to its part kind).
     */
    record Seen(boolean sameBlockEntity, Map<Direction, ?> before, Map<Direction, ?> after) {
        Seen {
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }

    /** {@link #decide}'s answer: the verdict and, for {@link Verdict#WRITE} only, the index of the position. */
    record Decision(Verdict verdict, int placedAt) {
    }

    /**
     * The whole decision over the watched positions, on plain values. A replaced block entity is another change.
     * The new sides are summed over every position (two positions each gaining a side is two). The position of a
     * WRITE is the one that gained the side. The hand drop is {@code countBefore - countAfter}, and the mod's own rule
     * takes one, none in creative mode.
     */
    static Decision decide(List<Seen> seen, Object kind, int countBefore, int countAfter, boolean creative) {
        int added = 0;
        boolean addedMatches = true;
        boolean otherChange = false;
        int placedAt = -1;
        for (int index = 0; index < seen.size(); index++) {
            Seen position = seen.get(index);
            if (!position.sameBlockEntity()) {
                otherChange = true;
                continue;
            }
            Change change = change(position.before(), position.after());
            added += change.added().size();
            if (change.otherChange()) otherChange = true;
            for (Object type : change.added()) {
                if (type != kind) addedMatches = false;
                placedAt = index;
            }
        }
        int expectedDrop = creative ? 0 : 1;
        Verdict verdict = verdict(added, addedMatches, otherChange, countBefore - countAfter, expectedDrop);
        return new Decision(verdict, verdict == Verdict.WRITE ? placedAt : -1);
    }

    /** What one call did, on plain values. */
    enum Verdict {
        /** No new side: nothing written, nothing counted. */
        NONE,
        /** One new side of the item's own kind, nothing else changed, the hand changed by the mod's rule. */
        WRITE,
        /** A new side the rule does not explain: no row, one count. */
        UNEXPLAINED
    }

    /**
     * The decision: no new side is {@link Verdict#NONE}; exactly one new side of the used item's own kind, no other
     * change at the watched block entities, and a hand change of exactly {@code expectedDrop} is
     * {@link Verdict#WRITE}; anything else with a new side is {@link Verdict#UNEXPLAINED}.
     */
    static Verdict verdict(int added, boolean addedMatches, boolean otherChange, int handDrop, int expectedDrop) {
        if (added <= 0) return Verdict.NONE;
        if (added == 1 && addedMatches && !otherChange && handDrop == expectedDrop) return Verdict.WRITE;
        return Verdict.UNEXPLAINED;
    }

    /**
     * The new sides (each with its part kind) and whether anything else changed: a side that held a part before and
     * now holds another kind or none.
     */
    static Change change(Map<Direction, ?> before, Map<Direction, ?> after) {
        List<Object> added = new ArrayList<>(1);
        boolean other = false;
        for (Direction side : Direction.values()) {
            Object was = before.get(side);
            Object now = after.get(side);
            if (was == null && now != null) added.add(now);
            else if (was != null && was != now) other = true;
        }
        return new Change(List.copyOf(added), other);
    }

    /** {@link #change}'s answer. */
    record Change(List<Object> added, boolean otherChange) {
        Change {
            added = List.copyOf(added);
        }
    }

    /** The part kinds on each side of a multi-part block entity (none for any other block entity). */
    private static Map<Direction, IPartType<?, ?>> partsOf(BlockEntity blockEntity) {
        Map<Direction, IPartType<?, ?>> parts = new EnumMap<>(Direction.class);
        if (!(blockEntity instanceof BlockEntityMultipartTicking tile)) return parts;
        Map<Direction, IPartType<?, ?>> held = tile.getPartContainer().getParts();
        for (Direction side : Direction.values()) {
            IPartType<?, ?> type = held.get(side);
            if (type != null) parts.put(side, type);
        }
        return parts;
    }

    /** One watched position before the call: its multi-part block entity and its parts. */
    private record Watched(BlockPos position, BlockEntity blockEntity, Map<Direction, IPartType<?, ?>> parts) {
        Watched {
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(blockEntity, "blockEntity");
            Objects.requireNonNull(parts, "parts");
        }

        /** Adds the position only when it is loaded and holds a multi-part block entity (else it is not watched). */
        static void readInto(List<Watched> watched, ServerLevel level, BlockPos position) {
            if (!level.isLoaded(position)) return;
            BlockEntity blockEntity = level.getBlockEntity(position);
            if (!(blockEntity instanceof BlockEntityMultipartTicking)) return;
            watched.add(new Watched(position, blockEntity, partsOf(blockEntity)));
        }
    }
}
