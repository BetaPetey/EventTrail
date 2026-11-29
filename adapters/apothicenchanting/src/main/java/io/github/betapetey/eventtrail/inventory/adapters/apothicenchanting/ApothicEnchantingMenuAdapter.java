package io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting;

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

public final class ApothicEnchantingMenuAdapter implements MenuTransactionAdapter {
    public ApothicEnchantingMenuAdapter() {}

    @Override public String adapterId() { return "apothicenchanting-1.6.4-library"; }
    @Override public boolean exact() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.AUTHORITATIVE_OPERATION; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        try {
            if (context == null || !ApothicEnchantingBinding.isLibraryMenuFamily(context.menu())) {
                return AdapterMatch.NO_MATCH;
            }
            if (ApothicEnchantingBinding.isLibraryMenu(context.menu())) {
                if (!ApothicEnchantingBinding.human(context.player()) || context.player().containerMenu != context.menu()) return AdapterMatch.AMBIGUOUS;
                if (ApothicEnchantingBinding.bind(context) != null) return AdapterMatch.SUPPORTED;
                if (AdapterFailSafe.active(AdapterKey.APOTHIC_ENCHANTING)) {
                    RecordingGaps.bindingShapeFailed(AdapterKey.APOTHIC_ENCHANTING,
                            "adapter:ApothicEnchantingMenuAdapter.match");
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:ApothicEnchantingMenuAdapter.match", failure);
        }
        return AdapterMatch.AMBIGUOUS;
    }

    static Optional<ApothicEnchantingBinding> current(MenuAdapterContext context) {
        try {
            return Optional.ofNullable(ApothicEnchantingBinding.bind(context));
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:ApothicEnchantingMenuAdapter.current", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContainerTarget> resolveAuthoritativeTarget(MenuAdapterContext context) {
        try {
            return current(context).map(ApothicEnchantingBinding::target);
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:ApothicEnchantingMenuAdapter.resolveAuthoritativeTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        try {
            return current(context).map(binding -> new MenuAccessTarget(binding.target(), binding.targetId()));
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:ApothicEnchantingMenuAdapter.resolveContainerAccessTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return current(context).map(binding -> {
            var tile = binding.tile();
            var menu = binding.menu();
            return () -> current(context)
                    .filter(actual -> actual.tile() == tile && actual.menu() == menu)
                    .isPresent();
        });
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        try {
            if (context == null || context.player() == null || slot == null || slot.index != index) {
                return InventorySlotRole.UNKNOWN;
            }
            if (ApothicEnchantingBinding.isPlayerSlot(context.player().getInventory(), index, slot)) {
                return InventorySlotRole.PLAYER;
            }
            return index >= 0 && index < 3 ? InventorySlotRole.DISPLAY_ONLY : InventorySlotRole.UNKNOWN;
        } catch (RuntimeException | LinkageError failure) {
            observationFailed("adapter:ApothicEnchantingMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    static void observationFailed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.APOTHIC_ENCHANTING, site, failure);
    }
}
