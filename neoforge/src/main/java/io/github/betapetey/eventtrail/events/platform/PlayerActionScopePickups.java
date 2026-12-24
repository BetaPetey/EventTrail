package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemPickupEvidence;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/** GF-PICKUP-DIRECT: allocates the player's net gains to the click's takes and block targets. */
final class PlayerActionScopePickups {
    static final int MAX_TAKEN = 64;
    static final double MAX_TAKE_DISTANCE = 8.0;
    static final UUID NO_ENTITY = new UUID(0L, 0L);
    static final int DROP_ROLLS = 8;

    record Taken(UUID entityId, AuditLocation location, ItemStack stack) {
    }

    /**
     * A block that changed in the click. {@code kinds}: what it gave for certain, seen in the draws of its loot. No draw
     * shows what it can't have given, so every target can have given any item. No location: it has no line of its own.
     */
    record Target(AuditLocation location, Set<Item> kinds) {
    }

    record Credit(UUID entityId, AuditLocation location, ItemStack sample, long count) {
        /** No item entity was seen: the block's drops went straight into the inventory. */
        boolean fromBlock() {
            return NO_ENTITY.equals(entityId);
        }
    }

    @FunctionalInterface
    interface DropKinds {
        Set<Item> roll(Level level, BlockPos position, BlockState state, ServerPlayer player);
    }

    private static DropKinds dropRoll = PlayerActionScopePickups::rollKinds;

    private PlayerActionScopePickups() {
    }

    static void setDropRoll(DropKinds roll) {
        dropRoll = roll;
    }

    static void resetDropRoll() {
        dropRoll = PlayerActionScopePickups::rollKinds;
    }

    static boolean keepsTake(boolean use, boolean hasInventory, boolean ticket, boolean suspended, boolean foreign,
                             boolean sameLevel, Entity.RemovalReason reason, ItemStack stack,
                             DoubleSupplier distanceSquared, BooleanSupplier command, BooleanSupplier explosion) {
        return use && hasInventory && !ticket && !suspended && !foreign && sameLevel
                && (reason == Entity.RemovalReason.DISCARDED || reason == Entity.RemovalReason.KILLED)
                && stack != null && !stack.isEmpty()
                && distanceSquared.getAsDouble() <= MAX_TAKE_DISTANCE * MAX_TAKE_DISTANCE
                && !command.getAsBoolean() && !explosion.getAsBoolean();
    }

    static Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> leftover(
            Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains, List<PlayerActionScopeGains.Grant> grants) {
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> left = new LinkedHashMap<>(gains);
        for (PlayerActionScopeGains.Grant grant : grants) {
            spend(left, InventoryItemIdentity.of(grant.sample()), grant.count());
        }
        return left;
    }

    static List<Credit> allocate(List<Taken> taken, List<Target> targets,
                                 Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> left) {
        return allocate(taken, left, () -> targets, () -> { });
    }

    /**
     * What came from the ground first, then what came straight out of a block. The inventory says how much of an item came,
     * never from where, so a block gets what it gave for certain only when it is the click's one target; with another one
     * nobody does and {@code severalGivers} runs once. A target with no location never gets a credit.
     */
    static List<Credit> allocate(List<Taken> taken, Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> left,
                                 Supplier<List<Target>> targets, Runnable severalGivers) {
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> remaining = new LinkedHashMap<>(left);
        List<Credit> credits = new ArrayList<>();
        for (Taken take : taken) {
            InventoryItemIdentity identity = InventoryItemIdentity.of(take.stack());
            PlayerActionScopeGains.Gain gain = remaining.get(identity);
            if (gain == null) continue;
            long count = Math.min(gain.count(), take.stack().getCount());
            if (count <= 0L) continue;
            credits.add(new Credit(take.entityId(), take.location(), gain.sample(), count));
            spend(remaining, identity, count);
        }
        if (remaining.isEmpty()) return List.copyOf(credits);
        List<Target> givers = targets.get();
        boolean several = false;
        for (Target target : givers) {
            var iterator = remaining.values().iterator();
            while (iterator.hasNext()) {
                PlayerActionScopeGains.Gain gain = iterator.next();
                if (!target.kinds().contains(gain.sample().getItem())) continue;
                if (givers.size() > 1) {
                    several = true;
                } else if (target.location() != null) {
                    credits.add(new Credit(NO_ENTITY, target.location(), gain.sample(), gain.count()));
                }
                iterator.remove();
            }
            if (remaining.isEmpty()) break;
        }
        if (several) severalGivers.run();
        return List.copyOf(credits);
    }

    private static void spend(Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> left,
                              InventoryItemIdentity identity, long count) {
        left.computeIfPresent(identity, (key, gain) -> {
            long remaining = gain.count() - count;
            return remaining > 0L ? new PlayerActionScopeGains.Gain(gain.sample(), remaining) : null;
        });
    }

    static Set<Item> dropKinds(Level level, BlockPos position, BlockState before, BlockState after,
                               ServerPlayer player) {
        try {
            Set<Item> kinds = new HashSet<>(dropRoll.roll(level, position, before, player));
            kinds.removeAll(dropRoll.roll(level, position, after, player));
            kinds.remove(Items.AIR);
            return Set.copyOf(kinds);
        } catch (Throwable unreadable) {
            return Set.of();
        }
    }

    private static Set<Item> rollKinds(Level level, BlockPos position, BlockState state, ServerPlayer player) {
        if (!(level instanceof ServerLevel world)) {
            throw new IllegalStateException("Block loot needs a server level");
        }
        MinecraftServer server = world.getServer();
        if (server == null) throw new IllegalStateException("Block loot needs a server");
        ResourceKey<LootTable> key = state.getBlock().getLootTable();
        if (BuiltInLootTables.EMPTY.equals(key)) return Set.of();
        LootTable table = server.reloadableRegistries().getLootTable(key);
        if (table == LootTable.EMPTY) throw new IllegalStateException("Block loot table is missing");
        LootParams params = new LootParams.Builder(world)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(position))
                .withParameter(LootContextParams.TOOL, player.getMainHandItem().copy())
                .withParameter(LootContextParams.THIS_ENTITY, player)
                .withParameter(LootContextParams.BLOCK_STATE, state)
                .create(LootContextParamSets.BLOCK);
        Set<Item> kinds = new HashSet<>();
        for (int seed = 1; seed <= DROP_ROLLS; seed++) {
            LootContext context = new LootContext.Builder(params)
                    .withOptionalRandomSource(RandomSource.create(seed))
                    .create(Optional.empty());
            table.getRandomItemsRaw(context, stack -> {
                if (!stack.isEmpty() && stack.getItem() != Items.AIR) kinds.add(stack.getItem());
            });
        }
        return kinds;
    }

    static List<AuditRecord> rows(Credit credit, ActorProvenance actor, long now, boolean captureFull) {
        List<AuditRecord> rows = new ArrayList<>();
        long remaining = credit.count();
        while (remaining > 0L) {
            int count = (int) Math.min(remaining, credit.sample().getMaxStackSize());
            ItemStack stack = credit.sample().copyWithCount(count);
            CommittedItemPickupEvidence evidence = new CommittedItemPickupEvidence(now, credit.entityId(), actor,
                    credit.location().dimensionId(), credit.location().position(), stack,
                    CommittedItemPickupEvidence.ProofKind.PLAYER_INVENTORY_NET_GAIN);
            rows.add(ItemPickupEvidenceNormalizer.toAuditRecord(evidence, captureFull));
            remaining -= count;
        }
        return List.copyOf(rows);
    }
}
