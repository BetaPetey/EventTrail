package io.github.betapetey.eventtrail.util;

import com.mojang.serialization.DataResult;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Turns items and blocks into the data that is stored with an entry, and stored data back into items. */
public class ItemAndBlockData {
    /**
     * The largest count {@code ItemStack.CODEC} accepts: its {@code count} field is
     * {@code ExtraCodecs.intRange(1, 99)} on 1.21.1. A stack-upgraded cell or drawer moves far more
     * than that in one row, so a larger stack is encoded and decoded through a count-1 copy and
     * its exact count is kept in the same top-level {@code count} field (KL-68).
     */
    static final int ITEM_CODEC_MAX_COUNT = 99;
    private static final String STACK_COUNT_KEY = "count";
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final long SERIALIZATION_WARNING_INTERVAL_MS = 60_000L;
    private static final AtomicLong nextSerializationWarning = new AtomicLong();
    private static final LongAdder suppressedSerializationWarnings = new LongAdder();

    /** The registries of the running server. Items need them: enchantments, for example, are looked up there. */
    private static HolderLookup.Provider serverRegistries() {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) throw new IllegalStateException("No server is running.");
        return server.registryAccess();
    }

    /**
     * Returns the bounded SNBT representation stored in audit rows. The NBT
     * estimate is checked before SNBT rendering so a large tag cannot create a
     * long-lived audit String, and the rendered form has its own final bound.
     */
    public static String stackToAuditString(ItemStack stack, boolean captureFullMetadata) {
        if (!captureFullMetadata && stack != null && !stack.isEmpty()) {
            return fallbackStackTag(stack, EventTrailTextBounds.METADATA_REASON_BUFFER_PRESSURE).toString();
        }
        return stackToAuditString(stack, value -> plainItemToData(value, serverRegistries()));
    }

    /**
     * The only correct reader of stored item SNBT: a count above 99 is kept outside the codec's range.
     * The returned stack can exceed its max stack size; split by getMaxStackSize() before putting it
     * into a slot.
     */
    public static StackDecodeResult readStack(CompoundTag tag) {
        try {
            return readStack(tag, serverRegistries());
        } catch (RuntimeException exception) {
            reportSerializationFailure("item read", itemIdentity(tag), exception);
            return new StackDecodeResult(ItemStack.EMPTY, true, null);
        }
    }

    /**
     * The only correct reader of stored item SNBT: a count above 99 is kept outside the codec's range.
     * The returned stack can exceed its max stack size; split by getMaxStackSize() before putting it
     * into a slot.
     */
    static StackDecodeResult readStack(CompoundTag tag, HolderLookup.Provider provider) {
        boolean metadataUnavailable = tag != null && tag.getBoolean(EventTrailTextBounds.METADATA_UNAVAILABLE_KEY);
        String metadataReason = tag != null && tag.contains(EventTrailTextBounds.METADATA_REASON_KEY)
                ? tag.getString(EventTrailTextBounds.METADATA_REASON_KEY)
                : null;
        try {
            StackRebuild rebuilt = dataToItem(tag, provider);
            if (rebuilt.rebuilt()) {
                return new StackDecodeResult(rebuilt.stack(), metadataUnavailable, metadataReason);
            }
        } catch (RuntimeException exception) {
            reportSerializationFailure("item read", itemIdentity(tag), exception);
            return new StackDecodeResult(ItemStack.EMPTY, true, metadataReason);
        }

        reportSerializationFailure("item read", itemIdentity(tag), null);
        return new StackDecodeResult(ItemStack.EMPTY, true, metadataReason);
    }

    /**
     * What Minecraft saves for this block, without its position and its ID. Only on the server's thread. What goes
     * wrong in the block's own code goes on to the caller.
     */
    public static CompoundTag blockToData(BlockEntity block) {
        return blockToData(block, serverRegistries());
    }

    static CompoundTag blockToData(BlockEntity block, HolderLookup.Provider registries) {
        return block.saveWithoutMetadata(registries);
    }

    /**
     * The data to store for an item. It never fails: when the item can't be saved in full, a stub with its ID and
     * its exact count takes its place, so the entry isn't lost. No item gives empty data.
     */
    static CompoundTag itemToData(ItemStack stack, StackEncoder encoder) {
        if (stack == null || stack.isEmpty()) return new CompoundTag();
        Throwable cause = null;
        try {
            if (encodeExact(stack, encoder) instanceof CompoundTag full) {
                // Measured here, before anybody makes a text of it: that text could fill the memory.
                int size = full.sizeInBytes();
                if (size <= EventTrailTextBounds.MAX_ITEM_METADATA_NBT_BYTES) return full;
                reportMetadataTooLarge("item write", itemIdentity(stack), size);
                return fallbackStackTag(stack, EventTrailTextBounds.METADATA_REASON_TOO_LARGE);
            }
        } catch (RuntimeException | LinkageError failure) {
            // A LinkageError comes from a mod whose parts don't fit together. The entry has to survive that, too.
            cause = failure;
        }
        reportSerializationFailure("item write", itemIdentity(stack), cause);
        return fallbackStackTag(stack, EventTrailTextBounds.METADATA_REASON_CODEC_FAILURE);
    }

    static CompoundTag itemToData(ItemStack stack, HolderLookup.Provider registries) {
        return itemToData(stack, value -> plainItemToData(value, registries));
    }

    static String stackToAuditString(ItemStack stack, StackEncoder encoder) {
        CompoundTag tag = itemToData(stack, encoder);
        String serialized = tag.toString();
        if (serialized.length() <= EventTrailTextBounds.MAX_ITEM_METADATA_CHARS) {
            return serialized;
        }

        reportMetadataTooLarge("item write", itemIdentity(stack), serialized.length());
        return fallbackStackTag(stack, EventTrailTextBounds.METADATA_REASON_TOO_LARGE).toString();
    }

    /**
     * The shared KL-68 encode step (ItemDetails plan 1.3 step 2): a count above the codec's range is encoded from a
     * count-1 copy (the codec's output does not depend on the count otherwise) and the exact count replaces the
     * copy's in the same field. Throws what the encoder throws; a non-compound result is returned as it is.
     */
    static Tag encodeExact(ItemStack stack, StackEncoder encoder) {
        int count = stack.getCount();
        boolean aboveCodecLimit = count > ITEM_CODEC_MAX_COUNT;
        Tag tag = encoder.encode(aboveCodecLimit ? stack.copyWithCount(1) : stack);
        if (aboveCodecLimit && tag instanceof CompoundTag compoundTag) compoundTag.putInt(STACK_COUNT_KEY, count);
        return tag;
    }

    /**
     * A rebuilt stack, or EMPTY with the codec's failed result (null when it gave an empty stack). The result is kept
     * unevaluated: its message is built only by the one caller that reports it (ItemDetails.capture, review m1).
     */
    record StackRebuild(ItemStack stack, DataResult<ItemStack> failure) {
        boolean rebuilt() {
            return stack != null && !stack.isEmpty();
        }
    }

    /**
     * Stored data back to an item with its exact count, which can be more than fits one slot. Reports nothing and
     * leaves the data as it is; what the codec throws goes on to the caller.
     */
    static StackRebuild dataToItem(CompoundTag data, HolderLookup.Provider registries) {
        if (data == null) return new StackRebuild(ItemStack.EMPTY, null);
        int count = storedCount(data);
        if (count == 0) return new StackRebuild(ItemStack.EMPTY, null);
        CompoundTag readable = data;
        if (count > ITEM_CODEC_MAX_COUNT) {
            readable = data.copy();
            readable.putInt(STACK_COUNT_KEY, 1);
        }
        DataResult<ItemStack> result =
                ItemStack.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), readable);
        // Only a full result counts. A part of an item would look like a complete one.
        ItemStack stack = result.result().orElse(null);
        if (stack == null) return new StackRebuild(ItemStack.EMPTY, result);
        if (stack.isEmpty()) return new StackRebuild(ItemStack.EMPTY, null);
        if (count > ITEM_CODEC_MAX_COUNT) stack.setCount(count);
        return new StackRebuild(stack, null);
    }

    /** The item that this data gives, or an empty stack when it gives none. */
    public static ItemStack itemOrEmpty(CompoundTag data, HolderLookup.Provider registries) {
        return dataToItem(data, registries).stack();
    }

    /**
     * The count in stored data: 1 when there's none, 0 when no item can have what stands there. The codec would
     * quietly read such a count as 1.
     */
    private static int storedCount(CompoundTag data) {
        Tag count = data.get(STACK_COUNT_KEY);
        if (count == null) return 1;
        if (!(count instanceof NumericTag number)) return 0;
        long value = number.getAsLong();
        return value < 1 || value > Integer.MAX_VALUE ? 0 : (int) value;
    }

    /**
     * One stack through Minecraft's own codec and nothing else: no limit on the size, no stub, and it fails for
     * more than {@value #ITEM_CODEC_MAX_COUNT} items.
     */
    static Tag plainItemToData(ItemStack stack, HolderLookup.Provider registries) {
        // The codec's own words stay out: they can hold the whole item as text.
        return ItemStack.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), stack)
                .result()
                .orElseThrow(() -> new IllegalStateException("Minecraft can't save this item in full."));
    }

    /** Kill-weapon fix: the bounded {id, count, marker, reason} stub for a stack whose text cannot be stored. */
    static CompoundTag unavailableStackTag(ItemStack stack, String reason) {
        return fallbackStackTag(stack, reason);
    }

    private static CompoundTag fallbackStackTag(ItemStack stack, String reason) {
        CompoundTag fallback = new CompoundTag();
        try {
            BuiltInRegistries.ITEM.getResourceKey(stack.getItem())
                    .map(key -> key.location().toString())
                    .ifPresent(id -> fallback.putString("id", id));
        } catch (RuntimeException | LinkageError ignored) {
            // Count and the explicit marker still truthfully preserve a partial audit record.
        }
        fallback.putInt("count", stack.getCount());
        fallback.putBoolean(EventTrailTextBounds.METADATA_UNAVAILABLE_KEY, true);
        fallback.putString(EventTrailTextBounds.METADATA_REASON_KEY, reason);
        return fallback;
    }

    static String itemIdentity(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return "empty item stack";
        }
        try {
            return BuiltInRegistries.ITEM.getResourceKey(stack.getItem())
                    .map(key -> key.location().toString())
                    .orElseGet(() -> sanitizeIdentity(stack.getItem().getClass().getName()));
        } catch (RuntimeException ignored) {
            return sanitizeIdentity(stack.getItem().getClass().getName());
        }
    }

    private static String itemIdentity(CompoundTag tag) {
        if (tag == null) {
            return "missing item tag";
        }
        return tag.contains("id")
                ? sanitizeIdentity(tag.getString("id"))
                : "item tag without id";
    }

    public static void reportSerializationFailure(String category, String identity, Throwable cause) {
        long now = System.currentTimeMillis();
        long next = nextSerializationWarning.get();
        if (now < next || !nextSerializationWarning.compareAndSet(next, now + SERIALIZATION_WARNING_INTERVAL_MS)) {
            suppressedSerializationWarnings.increment();
            return;
        }

        long suppressed = suppressedSerializationWarnings.sumThenReset();
        String reason = cause == null
                ? "codec returned no usable value"
                : sanitizeIdentity(cause.getClass().getSimpleName());
        LOGGER.warn(
                "EventTrail {} metadata serialization failed for {} ({}); storing an explicit unavailable marker{}",
                sanitizeIdentity(category),
                sanitizeIdentity(identity),
                reason,
                suppressed == 0 ? "" : "; " + suppressed + " similar warnings suppressed");
    }

    public static void reportMetadataTooLarge(String category, String identity, long measuredSize) {
        long now = System.currentTimeMillis();
        long next = nextSerializationWarning.get();
        if (now < next || !nextSerializationWarning.compareAndSet(next, now + SERIALIZATION_WARNING_INTERVAL_MS)) {
            suppressedSerializationWarnings.increment();
            return;
        }

        long suppressed = suppressedSerializationWarnings.sumThenReset();
        LOGGER.warn(
                "EventTrail {} metadata for {} exceeded its safe retained-size limit (measured {}); " +
                        "storing an explicit too-large marker{}",
                sanitizeIdentity(category), sanitizeIdentity(identity), Math.max(0L, measuredSize),
                suppressed == 0 ? "" : "; " + suppressed + " similar warnings suppressed");
    }

    /**
     * The item-details WARN (ItemDetails plan 1.3), on the same rate-limit gate as the two above: what the capture
     * found for an item, as one short reason code and detail. An overload of {@link #reportSerializationFailure}
     * would be ambiguous for its callers that pass a {@code null} cause.
     */
    static void reportDetailsFailure(String category, String identity, String detail) {
        long now = System.currentTimeMillis();
        long next = nextSerializationWarning.get();
        if (now < next || !nextSerializationWarning.compareAndSet(next, now + SERIALIZATION_WARNING_INTERVAL_MS)) {
            suppressedSerializationWarnings.increment();
            return;
        }

        long suppressed = suppressedSerializationWarnings.sumThenReset();
        LOGGER.warn(
                "EventTrail {} item details for {}: {}{}",
                sanitizeIdentity(category), sanitizeIdentity(withoutControls(identity)),
                sanitizeIdentity(withoutControls(detail)),
                suppressed == 0 ? "" : "; " + suppressed + " similar warnings suppressed");
    }

    /**
     * Review n5: a details WARN can carry codec message text, which can hold player-authored text. Every ISO control
     * character (ESC and the rest, not only CR, LF and TAB) becomes a space before the shared trim and cut.
     */
    static String withoutControls(String value) {
        if (value == null) return null;
        StringBuilder cleaned = null;
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            if (Character.isISOControl(c)) {
                if (cleaned == null) cleaned = new StringBuilder(value.length()).append(value, 0, index);
                cleaned.append(' ');
            } else if (cleaned != null) {
                cleaned.append(c);
            }
        }
        return cleaned == null ? value : cleaned.toString();
    }

    private static String sanitizeIdentity(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String sanitized = value.replaceAll("[\\r\\n\\t]", " ").trim();
        return sanitized.length() <= 160 ? sanitized : sanitized.substring(0, 160);
    }

    @FunctionalInterface
    interface StackEncoder {
        Tag encode(ItemStack stack);
    }

    public record StackDecodeResult(ItemStack stack, boolean metadataUnavailable, String metadataReason) {
    }
}
