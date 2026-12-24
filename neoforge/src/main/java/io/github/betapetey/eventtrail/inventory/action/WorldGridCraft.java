package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Snapshot;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryRoleResolver.RoleSnapshot;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView.CapturedSlot;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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

    /** A native result throw delivers nothing else. It throws the shown batch, or a part of it where the block makes less. */
    public static Result classifyDiscard(Probe probe, Snapshot before, Snapshot after,
                                         RoleSnapshot rolesBefore, RoleSnapshot rolesAfter, long discarded) {
        if (!probe.singleTake() || !before.cursor().isEmpty() || !after.cursor().isEmpty()
                || !before.player().equals(after.player())) {
            return refused("discard-changed");
        }
        return classify(probe, before, after, rolesBefore, rolesAfter, false, discarded);
    }

    /**
     * For a named screen whose shift-click hands over the shown result and uses nothing up: the player's inventory
     * gained exactly the shown stack, and nothing else changed anywhere.
     */
    public static Result classifyFreeQuickMove(Probe probe, Snapshot before, Snapshot after) {
        try {
            if (!deltas(before.device(), after.device()).isEmpty()
                    || !deltas(before.cursor(), after.cursor()).isEmpty()) return refused("more-changed");
            return deltas(before.player(), after.player()).equals(Map.of(probe.result(), probe.countBefore()))
                    ? new Result(true, probe.countBefore(), "") : refused("not-the-shown-result");
        } catch (RuntimeException malformed) {
            return refused("malformed");
        }
    }

    /**
     * A shift-click whose whole result went into the block's own cells, because the player had no room: what the player
     * holds is unchanged, storage cells gained only the shown result, and an ingredient was used up. The count is what
     * those cells gained. A result that was an ingredient too would make that count unsure, so it is refused.
     *
     * <p>A craft uses at least one item of an ingredient cell, so the cell that lost the most tells how many crafts there
     * were at most. A growth of more than those make holds items that something else put there, and is refused. It may be
     * less: a part that fits nowhere is lost.
     */
    public static Result classifyKept(Probe probe, Snapshot before, Snapshot after, List<CapturedSlot> cellsBefore,
                                      List<CapturedSlot> cellsAfter, boolean allowPartial) {
        try {
            if (probe.singleTake() || !before.player().equals(after.player())
                    || !before.cursor().equals(after.cursor())) return refused("not-kept");
            if (cellsBefore.size() != cellsAfter.size()) return refused("cells-changed");
            long kept = 0L;
            long crafts = 0L;
            boolean ingredientUsed = false;
            for (int index = 0; index < cellsBefore.size(); index++) {
                CapturedSlot was = cellsBefore.get(index);
                CapturedSlot is = cellsAfter.get(index);
                if (was.equals(is)) continue;
                if (was.role() != InventorySlotRole.STORAGE || is.role() != InventorySlotRole.STORAGE) {
                    return refused("other-role-changed");
                }
                boolean wasResult = was.item().filter(probe.result()::equals).isPresent();
                boolean isResult = is.item().filter(probe.result()::equals).isPresent();
                if (wasResult && (!isResult || is.count() < was.count())) return refused("result-used-up");
                if (isResult) {
                    if (was.item().isPresent() && !wasResult) return refused("result-in-place-of-an-ingredient");
                    kept = Math.addExact(kept, is.count() - was.count());
                } else if (was.item().isPresent() && (!was.item().equals(is.item()) || is.count() < was.count())) {
                    ingredientUsed = true;
                    crafts = Math.max(crafts, usedUp(was, is));
                }
            }
            if (kept <= 0L) return refused("nothing-kept");
            if (!ingredientUsed) return refused("nothing-used-up");
            if (!allowPartial && kept % probe.countBefore() != 0L) return refused("partial-craft");
            if (crafts == 0L) return refused("crafts-unclear");
            if (kept > Math.multiplyExact(crafts, probe.countBefore())) return refused("more-than-the-crafts-make");
            return new Result(true, kept, "");
        } catch (ArithmeticException overflow) {
            return refused("count-overflow");
        } catch (RuntimeException malformed) {
            return refused("malformed");
        }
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

    /**
     * How many items an ingredient cell used up. An emptied cell may hold what its last item left, such as a bucket. It
     * is 0 for the same kind of item with other data, such as a worn tool: that does not tell how often it was used.
     */
    private static long usedUp(CapturedSlot was, CapturedSlot is) {
        if (was.item().equals(is.item())) return was.count() - is.count();
        boolean sameKind = is.item().isPresent()
                && was.item().orElseThrow().registryId().equals(is.item().orElseThrow().registryId());
        return sameKind ? 0L : was.count();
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
