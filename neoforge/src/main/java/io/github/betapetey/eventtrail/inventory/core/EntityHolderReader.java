package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/**
 * GF-VANILLA-ENTITY: a per-mod entity-holder reader. It answers one question: "for this entity, which stacks does the
 * mod's own holder keep right now?" (a cart's record, a boat's banner, a stand's accessory slots). The entity-store
 * rule ({@code EntityStoreActions}) asks every registered reader before and after a real survival or creative
 * player's own right click on an entity, adds what they return to the vanilla holders it reads itself (an item
 * frame's item and every equipment slot of a living entity), and writes a deposit or withdrawal at the entity only
 * when the player's inventory exactly balances the change.
 *
 * <p>The contract, for every implementation:</p>
 * <ul>
 *   <li>A public final class in its mod's adapter folder with a public no-argument constructor, listed once in
 *       {@link EntityHolderReaders}' table under its own adapter key. It holds no state between calls.</li>
 *   <li>{@link #heldStacks} returns the stacks the mod's holder keeps on {@code entity} now: an empty list for an
 *       entity that is not its mod's holder, or a holder that is empty. Never null. The order and grouping do not
 *       matter (the rule compares totals per exact item). Live stacks may be returned: the registry copies them.</li>
 *   <li>It reads the entity only: never the player, a hand, an inventory, a scope or a tick; it writes nothing into
 *       the entity or the mod's objects, opens nothing and claims nothing.</li>
 *   <li>It never reads vanilla equipment slots ({@code LivingEntity#getItemBySlot}) or an item frame's item: the rule
 *       reads those itself, so a reader that also returned them would count them twice.</li>
 *   <li>It may throw: the registry runs every call through {@code AdapterFailSafe} under the reader's key (a missing
 *       class, field or method switches that key off until restart; any other failure skips that read), and an
 *       action whose readers did not answer the same way before and after writes no row.</li>
 *   <li>It decides nothing about the player: the rule refuses synthetic players, players in neither survival nor
 *       creative, and every action its guards cannot prove.</li>
 * </ul>
 */
public interface EntityHolderReader {
    /** The stacks the mod's own holder keeps on {@code entity} now; empty when it holds none or is not this mod's. */
    List<ItemStack> heldStacks(Entity entity);
}
