package io.github.betapetey.eventtrail.events.block;

/** Retained-size and work limits shared by committed block-effect evidence. */
public final class BlockAuditLimits {
    public static final int MAX_BLOCK_ENTITY_METADATA_NBT_BYTES = 64 * 1024;
    public static final int MAX_BLOCK_ENTITY_METADATA_CHARS = 64 * 1024;
    public static final int MAX_BLOCK_ENTITY_METADATA_UTF8_BYTES = 64 * 1024;
    public static final int MAX_PLACEMENT_METADATA_BYTES = 256 * 1024;
    public static final int MAX_PLACEMENT_MEMBERS = 512;
    /**
     * The hits on blocks that are looked at in one explosion. Each can become a row, and all rows of one explosion are
     * stored together or not at all. The queue to the writer holds 32,768 rows, and an explosion can have at most 64
     * parts of 1,023 rows. With more than either, none of its rows would be stored, so the limit stays below both.
     * At the limit the rows so far are kept, the explosion goes on, and its entry says that more isn't listed.
     */
    public static final int MAX_HITS_PER_EXPLOSION = 25_000;
    public static final int MAX_NBT_DEPTH = 64;
    public static final int MAX_NBT_NODES = 131_072;

    private BlockAuditLimits() {
    }
}
