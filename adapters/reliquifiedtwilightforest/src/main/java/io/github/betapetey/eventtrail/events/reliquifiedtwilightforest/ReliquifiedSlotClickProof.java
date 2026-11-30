package io.github.betapetey.eventtrail.events.reliquifiedtwilightforest;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.ItemClickOverrideProof;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.ICancellableEvent;

/** Records proof of the player's own click only after the mod's handler finishes with the click cancelled and changed. */
public final class ReliquifiedSlotClickProof {
    private static final ThreadLocal<Pending> PENDING = new ThreadLocal<>();

    private record Pending(ServerPlayer player, AbstractContainerMenu menu, Slot slot, ICancellableEvent event,
                           ItemStack slotBefore, ItemStack carriedBefore) {
    }

    private ReliquifiedSlotClickProof() {
    }

    public static void noted(
            Object event, Player player, AbstractContainerMenu menu, Slot slot, ClickAction action,
            ItemStack held, ItemStack slotStack) {
        try {
            PENDING.remove();
            if (action != ClickAction.SECONDARY) return;
            if (!(player instanceof ServerPlayer serverPlayer) || EventTrailEventHandler.isFakePlayer(serverPlayer)
                    || serverPlayer.isSpectator()) return;
            MinecraftServer server = serverPlayer.getServer();
            if (server == null || !server.isSameThread()) return;
            if (menu == null || slot == null || !(event instanceof ICancellableEvent cancellable)) return;
            if (CommandPresence.inCommand()) return;
            PENDING.set(new Pending(serverPlayer, menu, slot, cancellable, copy(slotStack), copy(held)));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            PENDING.remove();
            failed("hook:ReliquifiedSlotClickProof.noted", failure);
        }
    }

    public static void finished() {
        try {
            Pending pending = PENDING.get();
            PENDING.remove();
            if (pending == null || pending.player().containerMenu != pending.menu() || CommandPresence.inCommand()) return;
            boolean cancelled = pending.event().isCanceled();
            boolean slotChanged = !ItemStack.matches(pending.slotBefore(), pending.slot().getItem());
            boolean carriedChanged = !ItemStack.matches(pending.carriedBefore(), pending.menu().getCarried());
            if (!handled(cancelled, slotChanged, carriedChanged)) return;

            ItemClickOverrideProof.Recording recording = ItemClickOverrideProof.begin(
                    pending.player(), pending.menu(), pending.slot(), pending.slotBefore(), pending.carriedBefore());
            ItemClickOverrideProof.end(recording, true);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:ReliquifiedSlotClickProof.finished", failure);
        }
    }

    static boolean handled(boolean cancelled, boolean slotChanged, boolean carriedChanged) {
        return cancelled && (slotChanged || carriedChanged);
    }

    private static ItemStack copy(ItemStack stack) {
        return stack == null ? ItemStack.EMPTY : stack.copy();
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.RELIQUIFIED_TWILIGHT_FOREST, site, failure);
    }
}
