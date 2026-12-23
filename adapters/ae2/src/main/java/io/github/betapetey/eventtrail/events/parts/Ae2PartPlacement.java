package io.github.betapetey.eventtrail.events.parts;

import appeng.api.parts.IFacadeContainer;
import appeng.api.parts.IPartHost;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * An AE2 cable, side part or facade put onto a cable bus that is already there is a deposit of that item into the block,
 * the mirror of {@link Ae2PartReader}'s removal rows. The hooks stand around the two calls that put a piece in:
 * {@code PartPlacement.place}'s one {@code placePart} call and {@code FacadeItem.onItemUseFirst}'s one
 * {@code placeFacade} call. The position is the one AE2 itself chose, which for a part may be the block beside the
 * clicked one.
 *
 * <p>The rule: the same cable bus object stands there, exactly one of its slots changed, that slot was empty, and it now
 * holds the very piece object AE2's call put in. AE2 stores that object as it is, so nothing else can pass for it. AE2
 * takes one item for it, none in creative mode; both are the same row. A new cable bus writes nothing here: it is a new
 * block, and the existing place path writes its row. A refused or rolled back piece writes nothing.</p>
 *
 * <p>AE2's call runs exactly once. A new piece gets no row and one count when a machine put it in, when the item was not
 * the stack in the player's own hand, when a command was running at the call or was entered inside it, and when the rule
 * does not explain it.</p>
 */
public final class Ae2PartPlacement {
    /** The placement rows' provider id, row data frozen once shipped. */
    public static final String PROVIDER_ID = "ae2-part-placement";
    /** A piece went in that the rule does not explain: no row, one count. */
    static final String UNEXPLAINED = "placement-unexplained";

    private Ae2PartPlacement() {
    }

    /** Around AE2's {@code placePart}: its result is the part it put in, or null. */
    public static void part(AdapterKey key, String site, HookGuard.Original<?> once, Level level, BlockPos position,
                            UseOnContext context) {
        run(key, site, once::call, level, position, context, Host::read);
    }

    /** Around AE2's {@code placeFacade}: {@code facade} went in when it answers true. */
    public static void facade(AdapterKey key, String site, HookGuard.Original<Boolean> once, Object facade, Level level,
                              BlockPos position, UseOnContext context) {
        run(key, site, () -> Boolean.TRUE.equals(once.call()) ? facade : null, level, position, context, Host::read);
    }

    /**
     * The shared body. {@code call} runs AE2's call and gives the piece it put in, or null; {@code reader} gives what a
     * block entity holds, or null when it is no cable bus.
     */
    static void run(AdapterKey key, String site, Supplier<?> call, Level level, BlockPos position,
                    UseOnContext context, Function<BlockEntity, Held> reader) {
        if (!(level instanceof ServerLevel serverLevel) || !serverLevel.getServer().isSameThread() || position == null
                || context == null) {
            call.get();
            return;
        }
        ServerPlayer player = context.getPlayer() instanceof ServerPlayer user && user.serverLevel() == serverLevel
                && PartRemovalAuditBridge.liveActor(user) ? user : null;
        ItemStack stack = context.getItemInHand();
        boolean ownHand = player != null && !stack.isEmpty() && player.getItemInHand(context.getHand()) == stack;
        ItemStack deposited = stack.copyWithCount(1);
        BlockPos cell = position.immutable();
        Held before = reader.apply(serverLevel.getBlockEntity(cell));
        boolean inCommand = CommandPresence.inCommand();
        long commandEntries = CommandEntryCount.count();
        Object placed = call.get();
        boolean commandRan = inCommand || commandEntries != CommandEntryCount.count();
        Verdict verdict = decide(before, placed, () -> reader.apply(serverLevel.getBlockEntity(cell)));
        if (verdict == Verdict.NONE) return;
        if (player == null) {
            AdapterFailSafe.invalid(key, site, InPlaceMoveAudit.NOT_A_PLAYER);
        } else if (commandRan) {
            AdapterFailSafe.invalid(key, site, PartRemovalAuditBridge.COMMAND_RAN);
        } else if (verdict == Verdict.UNEXPLAINED || !ownHand) {
            AdapterFailSafe.invalid(key, site, UNEXPLAINED);
        } else {
            PartRemovalAuditBridge.recordPlacement(key, PROVIDER_ID, player, cell, deposited);
        }
    }

    /** What one call did. */
    enum Verdict {
        /** Nothing went in, or the block is new: nothing written, nothing counted. */
        NONE,
        /** One empty slot of the same cable bus now holds the placed piece, and nothing else there changed. */
        WRITE,
        /** A piece went in, but not in that way: no row, one count. */
        UNEXPLAINED
    }

    /** The whole decision on plain values; {@code after} is read only when a piece went into a standing cable bus. */
    static Verdict decide(Held before, Object placed, Supplier<Held> after) {
        if (before == null || placed == null) return Verdict.NONE;
        Held now = after.get();
        if (now == null || now.host() != before.host()) return Verdict.UNEXPLAINED;
        Set<String> slots = new HashSet<>(before.pieces().keySet());
        slots.addAll(now.pieces().keySet());
        int changed = 0;
        boolean filled = false;
        for (String slot : slots) {
            Object was = before.pieces().get(slot);
            Object is = now.pieces().get(slot);
            if (was == is) continue;
            changed++;
            filled = was == null && is == placed;
        }
        return changed == 1 && filled ? Verdict.WRITE : Verdict.UNEXPLAINED;
    }

    /** A cable bus at one moment: its own object and the piece object in each filled slot ({@link Ae2PartSlots}). */
    record Held(Object host, Map<String, Object> pieces) {
        Held {
            Objects.requireNonNull(host, "host");
            pieces = Map.copyOf(pieces);
        }
    }

    /** The only code here that names AE2's classes, so the rest runs in tests without AE2. */
    private static final class Host {
        static Held read(BlockEntity blockEntity) {
            if (!(blockEntity instanceof IPartHost host)) return null;
            Map<String, Object> pieces = new HashMap<>();
            put(pieces, Ae2PartSlots.partSlot(null), host.getPart(null));
            IFacadeContainer facades = host.getFacadeContainer();
            for (Direction side : Ae2PartSlots.SIDES) {
                put(pieces, Ae2PartSlots.partSlot(side), host.getPart(side));
                if (facades != null) put(pieces, Ae2PartSlots.facadeSlot(side), facades.getFacade(side));
            }
            return new Held(blockEntity, pieces);
        }

        private static void put(Map<String, Object> pieces, String slot, Object piece) {
            if (piece != null) pieces.put(slot, piece);
        }
    }
}
