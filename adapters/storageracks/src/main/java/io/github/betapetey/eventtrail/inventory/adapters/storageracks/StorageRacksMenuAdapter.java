package io.github.betapetey.eventtrail.inventory.adapters.storageracks;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import net.minecraft.world.inventory.Slot;

/** Exact deposit and access evidence for the Storage Racks controller's Insert screen. */
public final class StorageRacksMenuAdapter implements MenuTransactionAdapter {
    public StorageRacksMenuAdapter() {}

    @Override
    public String adapterId() {
        return "storageracks-1.13-insert-screen";
    }

    @Override
    public boolean exact() {
        return true;
    }

    @Override
    public ObservationStrategy observationStrategy() {
        return ObservationStrategy.AUTHORITATIVE_OPERATION;
    }

    @Override
    public boolean usesCapturedAccessAuthority() {
        return true;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        try {
            if (!StorageRacksBinding.isInsertMenuFamily(context.menu())) return AdapterMatch.NO_MATCH;
            if (!StorageRacksBinding.isInsertMenu(context.menu())) return AdapterMatch.AMBIGUOUS;
            if (!StorageRacksOperations.human(context.player()) || context.player().containerMenu != context.menu()) return AdapterMatch.AMBIGUOUS;
            if (StorageRacksBinding.bind(context) != null) return AdapterMatch.SUPPORTED;
            RecordingGaps.bindingShapeFailed(AdapterKey.STORAGE_RACKS, "adapter:StorageRacksMenuAdapter.match");
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.match", failure);
        }
        return AdapterMatch.AMBIGUOUS;
    }

    static Optional<StorageRacksBinding> current(MenuAdapterContext context) {
        try {
            return Optional.ofNullable(StorageRacksBinding.bind(context));
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.current", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContainerTarget> resolveAuthoritativeTarget(MenuAdapterContext context) {
        try {
            return current(context).map(StorageRacksBinding::target);
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.resolveAuthoritativeTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        try {
            return current(context).map(binding -> new MenuAccessTarget(binding.target(), binding.targetId()));
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.resolveContainerAccessTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        try {
            var binding = current(context).orElse(null);
            if (binding == null) return Optional.empty();
            var controller = binding.controller();
            var menu = binding.menu();
            return Optional.of(() -> current(context)
                    .filter(fresh -> fresh.controller() == controller && fresh.menu() == menu).isPresent());
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.captureAccessGuard", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        try {
            if (context != null && context.player() != null && StorageRacksBinding.isInsertMenu(context.menu())) {
                if (StorageRacksBinding.isPlayerSlot(context.player().getInventory(), index, slot)) return InventorySlotRole.PLAYER;
                if (StorageRacksBinding.isInsertSlot(index, slot)) return InventorySlotRole.DISPLAY_ONLY;
            }
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:StorageRacksMenuAdapter.classifySlot", failure);
        }
        return InventorySlotRole.UNKNOWN;
    }

    static void observationFailed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.STORAGE_RACKS, site, failure);
    }
}
