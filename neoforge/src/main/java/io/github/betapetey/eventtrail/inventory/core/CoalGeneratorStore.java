package io.github.betapetey.eventtrail.inventory.core;

/**
 * Integrated Dynamics' Coal Generator. Its one fuel cell is in a store of the CyclopsCore library, which keeps its items
 * in an array of its own and is no NeoForge or vanilla store. The machine's own subclass of it only adds a distance rule.
 */
final class CoalGeneratorStore {
    private static final String DYNAMICS = "org.cyclops.integrateddynamics.";
    private static final String GENERATOR = DYNAMICS + "blockentity.BlockEntityCoalGenerator";
    private static final String STORE = DYNAMICS + "core.blockentity.BlockEntityCableConnectableInventory$2";
    static final String FUEL_SLOT = DYNAMICS + "inventory.slot.FurnaceFuelSlotExtended";

    private CoalGeneratorStore() {}

    /** The generator's cell, or null when this is no such store of exactly this generator. */
    static OwnedBackingProof.Leaf leaf(Object owner, Object store) throws ReflectiveOperationException {
        if (!owner.getClass().getName().equals(GENERATOR) || !store.getClass().getName().equals(STORE)
                || OwnedBackingProof.readMachineMenuField(store.getClass(), "this$0", store) != owner) return null;
        return new OwnedBackingProof.Leaf(store, OwnedBackingProof.Kind.CONTAINER, 1, owner,
                OwnedBackingProof.readMachineMenuField(store.getClass().getSuperclass(), "contents", store));
    }
}
