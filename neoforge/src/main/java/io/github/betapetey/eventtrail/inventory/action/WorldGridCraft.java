package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Snapshot;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryRoleResolver.RoleSnapshot;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Proves a take from a declared world grid using the two custody captures of one click. */
public final class WorldGridCraft {
    private WorldGridCraft() {
    }

    public record Probe(InventoryItemIdentity result, long countBefore, boolean singleTake) {
        public Probe {
            Objects.requireNonNull(result, "result");
            if (countBefore <= 0L) {
                throw new IllegalArgumentException("The shown count must be positive");
            }
        }
    }

    public record Result(boolean craft, long crafted, String reason) {
    }

    public static Result classify(Probe probe, Snapshot before, Snapshot after,
                                  RoleSnapshot rolesBefore, RoleSnapshot rolesAfter) {
        return classify(probe, before, after, rolesBefore, rolesAfter, false);
    }

    /** A pinned Robit quick move can commit a craft while only part of its result fits in the actor inventory. */
    public static Result classify(Probe probe, Snapshot before, Snapshot after,
                                  RoleSnapshot rolesBefore, RoleSnapshot rolesAfter, boolean allowPartialQuickMove) {
        return classify(probe, before, after, rolesBefore, rolesAfter, allowPartialQuickMove, 0L);
    }

    /** A native result throw must account for the whole taken batch with no other delivery. */
    public static Result classifyFullDiscard(Probe probe, Snapshot before, Snapshot after,
                                             RoleSnapshot rolesBefore, RoleSnapshot rolesAfter, long discarded) {
        if (!probe.singleTake() || discarded != probe.countBefore()
                || !before.cursor().isEmpty() || !after.cursor().isEmpty()
                || !before.player().equals(after.player())) {
            return refused("discard-changed");
        }
        return classify(probe, before, after, rolesBefore, rolesAfter, false, discarded);
    }

    private static Result classify(Probe probe, Snapshot before, Snapshot after, RoleSnapshot rolesBefore,
                                   RoleSnapshot rolesAfter, boolean allowPartialQuickMove, long discarded) {
        try {
            Objects.requireNonNull(rolesBefore, "rolesBefore");
            Objects.requireNonNull(rolesAfter, "rolesAfter");
            InventoryItemIdentity result = probe.result();
            long delivered = Math.addExact(delta(before.player(), after.player(), result),
                    delta(before.cursor(), after.cursor(), result));
            long crafted = Math.addExact(delivered, discarded);
            if (crafted <= 0L) return refused("nothing-taken");

            Map<InventoryItemIdentity, Long> player = deltas(before.player(), after.player());
            Map<InventoryItemIdentity, Long> cursor = deltas(before.cursor(), after.cursor());
            if (gainedDifferentResult(result, player) || gainedDifferentResult(result, cursor)) {
                return refused("result-changed");
            }
            for (var change : cursor.entrySet()) {
                if (!result.equals(change.getKey()) || change.getValue() < 0L) return refused("cursor-changed");
            }
            for (long change : player.values()) {
                if (change < 0L) return refused("player-lost-items");
            }

            Map<InventoryItemIdentity, Long> device = deltas(before.device(), after.device());
            Set<String> lostRegistryIds = new HashSet<>();
            boolean ingredientUsed = false;
            for (var change : device.entrySet()) {
                if (change.getValue() >= 0L) continue;
                InventoryItemIdentity item = change.getKey();
                lostRegistryIds.add(item.registryId());
                if (result.equals(item)) continue;
                if (player.getOrDefault(item, 0L) > 0L) return refused("hidden-withdrawal");
                ingredientUsed = true;
            }
            for (InventoryItemIdentity item : player.keySet()) {
                if (!result.equals(item) && lostRegistryIds.contains(item.registryId())) {
                    return refused("remainder-from-device");
                }
            }
            if (!ingredientUsed) return refused("nothing-used-up");
            for (InventorySlotRole role : InventorySlotRole.values()) {
                if (role == InventorySlotRole.STORAGE) continue;
                Map<InventoryItemIdentity, Long> roleBefore = rolesBefore.totals().getOrDefault(role, Map.of());
                Map<InventoryItemIdentity, Long> roleAfter = rolesAfter.totals().getOrDefault(role, Map.of());
                for (InventoryItemIdentity changed : deltas(roleBefore, roleAfter).keySet()) {
                    if (!result.equals(changed)) return refused("other-role-changed");
                }
            }
            if (probe.singleTake()) {
                if (crafted > probe.countBefore()) return refused("more-than-shown");
            } else if (!allowPartialQuickMove && crafted % probe.countBefore() != 0L) {
                return refused("partial-craft");
            }
            return new Result(true, crafted, "");
        } catch (ArithmeticException overflow) {
            return refused("count-overflow");
        } catch (RuntimeException malformed) {
            return refused("malformed");
        }
    }

    private static boolean gainedDifferentResult(
            InventoryItemIdentity result, Map<InventoryItemIdentity, Long> changes) {
        for (var change : changes.entrySet()) {
            InventoryItemIdentity item = change.getKey();
            if (change.getValue() > 0L && !result.equals(item) && result.registryId().equals(item.registryId())) {
                return true;
            }
        }
        return false;
    }

    private static long delta(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after,
                              InventoryItemIdentity item) {
        return Math.subtractExact(after.getOrDefault(item, 0L), before.getOrDefault(item, 0L));
    }

    private static Map<InventoryItemIdentity, Long> deltas(Map<InventoryItemIdentity, Long> before,
                                                         Map<InventoryItemIdentity, Long> after) {
        Set<InventoryItemIdentity> identities = new HashSet<>(before.keySet());
        identities.addAll(after.keySet());
        Map<InventoryItemIdentity, Long> changes = new HashMap<>();
        for (InventoryItemIdentity item : identities) {
            long change = delta(before, after, item);
            if (change != 0L) changes.put(item, change);
        }
        return changes;
    }

    private static Result refused(String reason) {
        return new Result(false, 0L, reason);
    }
}
