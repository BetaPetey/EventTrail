package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.core.BlockPos;

import java.util.Objects;
import java.util.UUID;

/**
 * Stable access and backing identity for one inventory session.
 *
 * <p>The context key is internal evidence state and is never rendered into a
 * EventTrail row. Coordinates identify the access point, which may differ from the
 * backing store for player-bound, network, or proxy inventories.</p>
 */
public record ContainerTarget(
        String dimensionId,
        Integer x,
        Integer y,
        Integer z,
        String label,
        AccessKind accessKind,
        BackingContextKind backingContextKind,
        String stableContextKey) {

    private static final String ENTITY_KEY_PREFIX = "eventtrail:entity:";

    public ContainerTarget {
        dimensionId = requireText(dimensionId, "dimensionId");
        // One text rule for every container label (clean, no lone surrogate, at most 256 UTF-8 bytes).
        label = ContainerLabelText.containerLabel(requireText(label, "label"));
        accessKind = Objects.requireNonNull(accessKind, "accessKind");
        backingContextKind = Objects.requireNonNull(backingContextKind, "backingContextKind");
        stableContextKey = requireText(stableContextKey, "stableContextKey");

        boolean anyCoordinate = x != null || y != null || z != null;
        boolean allCoordinates = x != null && y != null && z != null;
        if (anyCoordinate && !allCoordinates) {
            throw new IllegalArgumentException("Access coordinates must be all present or all absent");
        }
        if (backingContextKind == BackingContextKind.UNKNOWN) {
            throw new IllegalArgumentException("Unknown backing identity cannot produce audit evidence");
        }
    }

    public static ContainerTarget block(
            String dimensionId,
            BlockPos pos,
            String label,
            BackingContextKind backingContextKind,
            String stableContextKey) {
        Objects.requireNonNull(pos, "pos");
        return new ContainerTarget(
                dimensionId,
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                label,
                AccessKind.PHYSICAL,
                backingContextKind,
                stableContextKey);
    }

    /**
     * FU-219: the entity-bound form for a store an entity holds (a frame, a stand, a vehicle): the entity's block
     * position as the access point, {@link BackingContextKind#ENTITY_BOUND}, and the key {@link #entityKey}. It is the
     * same target the entity menu path writes (GF-OWNEDBACKING), so a direct-store row and a menu row of one entity
     * name one store, and {@link EntityBackingGuard} accepts it.
     */
    public static ContainerTarget entity(String dimensionId, BlockPos position, String label, UUID entityId) {
        return block(dimensionId, position, label, BackingContextKind.ENTITY_BOUND, entityKey(entityId));
    }

    /**
     * FU-272: the one label rule of an entity-held store, for the menu path and every entity-store writer: the
     * entity's display name, or {@code "Container"} when it is null or blank.
     */
    public static String entityLabel(String displayName) {
        return displayName == null || displayName.isBlank() ? "Container" : displayName;
    }

    /** The one stable key of an entity-held store: {@code eventtrail:entity:<uuid>}. */
    public static String entityKey(UUID entityId) {
        return ENTITY_KEY_PREFIX + Objects.requireNonNull(entityId, "entityId");
    }

    public boolean hasAccessPosition() {
        return x != null;
    }

    public BlockPos accessPosition() {
        if (!hasAccessPosition()) {
            throw new IllegalStateException("Target does not have a physical access position");
        }
        return new BlockPos(x, y, z);
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
