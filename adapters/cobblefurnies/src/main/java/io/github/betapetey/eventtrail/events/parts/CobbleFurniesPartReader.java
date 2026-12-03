package io.github.betapetey.eventtrail.events.parts;

import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * Reads the pot, concrete top and glass pane from the claimed block's state.
 * The same block entity survives the synchronous click. A stove drops its pot one cell above
 * the block, outside the collector's cell. A night stand or cabinet gives its piece to the
 * player and drops overflow at the player's drop point.
 */
public final class CobbleFurniesPartReader implements PartReader {
    private static final List<String> CLASSES = List.of(
            "com.lunazstudios.cobblefurnies.block.entity.StoveBlockEntity",
            "com.lunazstudios.cobblefurnies.block.entity.NightStandBlockEntity",
            "com.lunazstudios.cobblefurnies.block.entity.UpperCabinetBlockEntity",
            "com.lunazstudios.cobblefurnies.block.properties.CFBlockStateProperties",
            "com.lunazstudios.cobblefurnies.util.item.PotColor");

    private final Class<?> stove;
    private final Class<?> nightStand;
    private final Class<?> upperCabinet;
    private final BooleanProperty hasPot;
    private final EnumProperty<?> potColor;
    private final BooleanProperty hasConcrete;
    private final EnumProperty<?> concreteColor;
    private final BooleanProperty hasGlass;
    private final MethodHandle potItem;

    public CobbleFurniesPartReader() {
        ClassLoader loader = CobbleFurniesPartReader.class.getClassLoader();
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        stove = resolve(CLASSES.get(0), loader);
        nightStand = resolve(CLASSES.get(1), loader);
        upperCabinet = resolve(CLASSES.get(2), loader);
        Class<?> properties = resolve(CLASSES.get(3), loader);
        Class<?> potColorType = resolve(CLASSES.get(4), loader);
        hasPot = property(lookup, properties, "HAS_POT", BooleanProperty.class);
        potColor = valuesOf(property(lookup, properties, "POT_COLOR", EnumProperty.class), potColorType,
                properties.getName(), "POT_COLOR");
        hasConcrete = property(lookup, properties, "HAS_CONCRETE", BooleanProperty.class);
        concreteColor = valuesOf(property(lookup, properties, "CONCRETE_COLOR", EnumProperty.class), DyeColor.class,
                properties.getName(), "CONCRETE_COLOR");
        hasGlass = property(lookup, properties, "HAS_GLASS", BooleanProperty.class);

        MethodType type = MethodType.methodType(Item.class);
        try {
            potItem = lookup.findVirtual(potColorType, "getItem", type);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(potColorType.getName(), "getItem",
                    type.toMethodDescriptorString(), failure);
        } catch (IllegalAccessException failure) {
            throw MissingAdapterMemberException.inaccessible(potColorType.getName(), "getItem",
                    type.toMethodDescriptorString(), failure);
        }
    }

    @Override
    public boolean claims(BlockEntity blockEntity) {
        return stove.isInstance(blockEntity) || nightStand.isInstance(blockEntity) || upperCabinet.isInstance(blockEntity);
    }

    @Override
    public List<Piece> pieces(BlockEntity blockEntity) {
        if (!claims(blockEntity)) return List.of();
        BlockState state = blockEntity.getBlockState();
        boolean pot = state.hasProperty(hasPot) && state.getValue(hasPot);
        boolean concrete = state.hasProperty(hasConcrete) && state.getValue(hasConcrete);
        boolean glass = state.hasProperty(hasGlass) && state.getValue(hasGlass);
        Item potStackItem = pot && state.hasProperty(potColor) ? potItem(state.getValue(potColor)) : null;
        Item concreteStackItem = null;
        if (concrete && state.hasProperty(concreteColor)) {
            DyeColor color = (DyeColor) state.getValue(concreteColor);
            if (color != null) concreteStackItem = CobbleFurniesPartSlots.concreteItem(color.getName());
        }
        return CobbleFurniesPartSlots.pieces(pot, potStackItem, concrete, concreteStackItem, glass);
    }

    @Override
    public boolean recordsAdditions() {
        return true;
    }

    @Override
    public String additionProviderId() {
        return "cobblefurnies-part-placement";
    }

    private static Class<?> resolve(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException failure) {
            throw MissingAdapterMemberException.missingClass(name, failure);
        }
    }

    private static <T> T property(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<T> type) {
        MethodHandle getter;
        try {
            getter = lookup.findStaticGetter(owner, name, type);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, type.descriptorString(), failure);
        } catch (IllegalAccessException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, type.descriptorString(), failure);
        }
        try {
            return type.cast(getter.invoke());
        } catch (Throwable failure) {
            throw propagate(failure);
        }
    }

    /** A colour property whose values changed type switches the reader off here, like a missing member. */
    static EnumProperty<?> valuesOf(EnumProperty<?> property, Class<?> values, String owner, String name) {
        if (property == null || property.getValueClass() != values) {
            throw MissingAdapterMemberException.missing(owner, name, values.descriptorString(), null);
        }
        return property;
    }

    private Item potItem(Object color) {
        if (color == null) return null;
        try {
            return (Item) potItem.invoke(color);
        } catch (Throwable failure) {
            throw propagate(failure);
        }
    }

    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException("CobbleFurnies member invocation failed", failure);
    }
}
