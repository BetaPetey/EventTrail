package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemDropEvidence;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;
import java.util.function.Supplier;

/**
 * One thrown item whose own item swaps the ground entity for another one ({@code Item.hasCustomEntity}, for example a
 * Sophisticated Backpack with an Everlasting Upgrade). NeoForge asks the item for the new entity while the thrown one
 * joins the world, discards the thrown one, and queues the new one for the server's next task, so the throw has ended
 * before its item is in the world.
 *
 * <p>The link is made at NeoForge's own two calls: the item's factory gives the new entity for this exact thrown one,
 * and the very next queued task adds it. The drop window then decides about the throw as it does for any other (same
 * player, same stack, custody), and the row it keeps waits here until that task has run and the new entity itself is
 * live in the world. One throw gives at most one row; a refused, failed or changed entity gives none. The row stands
 * where the new entity entered the world, as an ordinary throw's does: another mod may move it on its way in.</p>
 */
public final class ReplacedToss {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    /** Made by the item's factory and not queued yet. Every factory call replaces or clears it. */
    private static final ThreadLocal<ReplacedToss> CREATED = new ThreadLocal<>();

    private final ItemEntity thrown;
    private final ItemEntity replacement;
    private final ItemStack stack;
    private Runnable row;
    private ResourceLocation dimension;
    private BlockPos place;
    private boolean entered;
    private boolean closed;

    private ReplacedToss(ItemEntity thrown, ItemEntity replacement, ItemStack stack) {
        this.thrown = thrown;
        this.replacement = replacement;
        this.stack = stack;
    }

    /** Runs the item's own factory once and returns its result unchanged. */
    public static Entity create(Entity joining, ItemStack stack, Supplier<Entity> factory) {
        CREATED.remove();
        if (!(joining instanceof ItemEntity thrown) || NeoForgeItemDropAuditBridge.openReplacements() == null) {
            return factory.get();
        }
        ItemStack before = stack.copy();
        Entity made = factory.get();
        if (made instanceof ItemEntity replacement && replacement != thrown) {
            CREATED.set(new ReplacedToss(thrown, replacement, before));
        }
        return made;
    }

    /** The task NeoForge queues for that new entity: the same task, followed by the check that the entity went in. */
    public static Runnable queue(Runnable task) {
        ReplacedToss toss = CREATED.get();
        if (toss == null) return task;
        CREATED.remove();
        List<ReplacedToss> open = NeoForgeItemDropAuditBridge.openReplacements();
        if (open == null || !(task instanceof TickTask tick)) return task;
        open.add(toss);
        return new TickTask(tick.getTick(), () -> {
            boolean returned = false;
            try {
                task.run();
                returned = true;
            } finally {
                toss.taskEnded(returned);
            }
        });
    }

    /**
     * The queued replacement of exactly this thrown entity, or null when it is not a faithful one: the same item, count
     * and components, in the same world, and never thrown by somebody else.
     */
    static ReplacedToss of(List<ReplacedToss> queued, ItemEntity thrown, ServerLevel level) {
        for (ReplacedToss toss : queued) {
            if (toss.thrown != thrown) continue;
            Entity owner = toss.replacement.getOwner();
            return !toss.closed && thrown.isRemoved() && thrown.level() == level && toss.replacement.level() == level
                    && ItemStack.matches(toss.stack, thrown.getItem()) && toss.unchanged()
                    && (owner == null || owner == thrown.getOwner()) ? toss : null;
        }
        return null;
    }

    ItemEntity replacement() {
        return replacement;
    }

    /** The drop window kept this throw: write its row once the replacement is in the world. */
    void keep(Runnable row) {
        if (closed || this.row != null) return;
        this.row = row;
        settle();
    }

    /** The same drop, at the block and in the world the replacement entered. */
    CommittedItemDropEvidence placed(CommittedItemDropEvidence drop) {
        return new CommittedItemDropEvidence(drop.timestamp(), drop.operationId(), drop.itemEntityId(), drop.actor(),
                dimension, place, drop.stack());
    }

    private void taskEnded(boolean returned) {
        try {
            entered = returned && replacement.level() instanceof ServerLevel level && unchanged()
                    && NeoForgeItemDropAuditBridge.worldAdmitted(level, replacement);
            if (entered) {
                dimension = replacement.level().dimension().location();
                place = replacement.blockPosition().immutable();
            } else {
                closed = true;
            }
            settle();
        } catch (RuntimeException | LinkageError failure) {
            failed(failure);
        }
    }

    private void failed(Throwable failure) {
        closed = true;
        LOGGER.error("Could not record a replaced item drop ({})", EventTrailDiagnostics.safeFailureSummary(failure));
        if (row != null) RecordingGaps.drop(null, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "swapped item drop");
    }

    private boolean unchanged() {
        return ItemStack.matches(stack, replacement.getItem());
    }

    private void settle() {
        if (closed || !entered || row == null) return;
        closed = true;
        try {
            row.run();
        } catch (RuntimeException | LinkageError failure) {
            failed(failure);
        }
    }
}
