package io.github.betapetey.eventtrail.mixin.actuallyadditions;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemPickupAuditBridge;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.function.Supplier;

/** Observes the pinned Pre listener's actual store, source changes and final commit. */
@Mixin(targets = "de.ellpeck.actuallyadditions.mod.event.CommonEvents", remap = false)
abstract class ActuallyAdditionsSackPickupMixin {
    private static final String CALLBACK =
            "onItemPickup(Lnet/neoforged/neoforge/event/entity/player/ItemEntityPickupEvent$Pre;)V";
    private static final String COMPONENT =
            "Lnet/minecraft/world/item/ItemStack;getOrDefault(Ljava/util/function/Supplier;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String SET_COUNT = "Lnet/minecraft/world/item/ItemStack;setCount(I)V";

    @WrapMethod(method = CALLBACK, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$sackCallback(ItemEntityPickupEvent.Pre event, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.sackCallback", original,
                once -> NeoForgeItemPickupAuditBridge.observeSackCallback(event, once::call), event);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE", target = COMPONENT, ordinal = 0),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private Object eventtrail$autoInsert(
            ItemStack sack, Supplier<DataComponentType<Boolean>> component, Object fallback,
            Operation<Object> original, ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.autoInsert",
                original, once -> {
                    Object result = once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof ->
                            proof.selectSack(sack, () -> sack.getOrDefault(component, false),
                                    Boolean.TRUE.equals(result)));
                }, sack, component, fallback);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE", target = COMPONENT, ordinal = 1),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private Object eventtrail$voidFilterInput(
            ItemStack sack, Supplier<?> component, Object fallback,
            Operation<Object> original, ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.voidFilterInput",
                original, once -> {
                    once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.inspectVoidFilter(sack));
                }, sack, component, fallback);
    }

    // The callback's only Optional.get unwraps SackManager.getHandler for this Sack.
    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE",
            target = "Ljava/util/Optional;get()Ljava/lang/Object;"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private Object eventtrail$handler(Optional<?> resolved, Operation<Object> original,
            ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.handler",
                original, once -> {
                    Object result = once.call();
                    if (result instanceof IItemHandler handler) {
                        NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.resolveStore(handler));
                    }
                }, resolved);
    }

    // This is the cell returned by getStackInSlot, immediately after the ordinary filter's success branch.
    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE", ordinal = 2,
            target = "Lnet/minecraft/world/item/ItemStack;isEmpty()Z"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$readCell(ItemStack stack, Operation<Boolean> original,
            ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.readCell",
                original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.readCell(stack));
                    once.call();
                }, stack);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE",
            target = "Lde/ellpeck/actuallyadditions/mod/util/StackUtil;grow(Lnet/minecraft/world/item/ItemStack;I)Lnet/minecraft/world/item/ItemStack;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$prepareOccupiedWrite(ItemStack cell, int count, Operation<ItemStack> original,
            ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS,
                "hook:ActuallyAdditionsSackPickupMixin.prepareOccupiedWrite", original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.beforeOccupiedWrite(cell, count));
                    once.call();
                }, cell, count);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;copy()Lnet/minecraft/world/item/ItemStack;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$prepareEmptyWrite(ItemStack source, Operation<ItemStack> original,
            ItemEntityPickupEvent.Pre event) {
        return HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.prepareEmptyWrite",
                original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.beforeEmptyWrite(source));
                    once.call();
                }, source);
    }

    // The two ordinary source changes run immediately after the corresponding real cell writes.
    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$shrinkAfterOccupiedCell(ItemStack source, int count, Operation<Void> original,
            ItemEntityPickupEvent.Pre event) {
        HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.shrinkAfterOccupiedCell",
                original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event,
                            proof -> proof.beforeSourceChange(source, false, false, count));
                    once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.afterSourceChange(source, false));
                }, source, count);
    }

    // The filter branches around this distinct call on a miss. There is no ordinary store on this branch.
    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE", target = SET_COUNT, ordinal = 0),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$voidSetCount(ItemStack source, int count, Operation<Void> original,
            ItemEntityPickupEvent.Pre event) {
        HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.voidSetCount",
                original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event,
                            proof -> proof.beforeSourceChange(source, true, true, count));
                    once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.afterSourceChange(source, true));
                }, source, count);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE", target = SET_COUNT, ordinal = 1),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$zeroAfterEmptyCell(ItemStack source, int count, Operation<Void> original,
            ItemEntityPickupEvent.Pre event) {
        HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.zeroAfterEmptyCell",
                original, once -> {
                    NeoForgeItemPickupAuditBridge.observeSack(event,
                            proof -> proof.beforeSourceChange(source, false, true, count));
                    once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.afterSourceChange(source, false));
                }, source, count);
    }

    @WrapOperation(method = CALLBACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/ItemEntity;setItem(Lnet/minecraft/world/item/ItemStack;)V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$commit(ItemEntity entity, ItemStack source, Operation<Void> original,
            ItemEntityPickupEvent.Pre event) {
        HookGuard.wrap(AdapterKey.ACTUALLYADDITIONS, "hook:ActuallyAdditionsSackPickupMixin.commit",
                original, once -> {
                    once.call();
                    NeoForgeItemPickupAuditBridge.observeSack(event, proof -> proof.commit(entity, source));
                }, entity, source);
    }
}
