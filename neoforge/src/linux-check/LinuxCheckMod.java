package io.github.betapetey.eventtrail.linuxcheck;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.ServerOpListEntry;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Test helper only, never shipped. It gives a Linux server without a game client two players,
 * real {@link ServerPlayer}s that the server's player list holds, whose clicks go in as the packets a
 * game client sends. It never touches EventTrail's classes, its settings or its database.
 *
 * <p>Console commands: {@code etcheck act} (Alex places three blocks, breaks one, opens the chest, puts 7 diamonds in
 * and closes it) and {@code etcheck look <tag>} (Steve, an operator, types EventTrail's own lookup and the helper
 * writes the chat lines Steve gets to the server log).</p>
 */
@Mod("etlinuxcheck")
public final class LinuxCheckMod {
    private static final Logger LOG = LogManager.getLogger("etcheck");
    private static final String LOOKUP = "eventtrail lookup global time:1h player:Alex per-page:50";
    private static final int STEP_TICKS = 10;
    private static final int LOOK_LIMIT_TICKS = 900;

    private interface Step { void run() throws Exception; }

    private final Deque<Step> steps = new ArrayDeque<>();
    private String job;
    private int wait;
    private int sequence;
    private Actor actor;
    private BlockPos stone, slime, chest;

    private String lookTag;
    private int lookTicks;
    private int lookSettle;
    private final List<String> lookLines = new ArrayList<>();

    public LinuxCheckMod() {
        NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, this::register);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, this::tick);
    }

    private void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("etcheck")
                .requires(source -> source.hasPermission(4))
                .then(Commands.literal("act").executes(context -> begin("ACT",
                        () -> planAct(context.getSource().getServer()))))
                .then(Commands.literal("look").then(Commands.argument("tag", StringArgumentType.word())
                        .executes(context -> {
                            String tag = StringArgumentType.getString(context, "tag");
                            return begin("LOOK " + tag, () -> planLook(context.getSource().getServer(), tag));
                        }))));
    }

    private int begin(String name, Step plan) {
        if (job != null) {
            LOG.error("ETCHECK {} FAILED: {} is still running", name, job);
            return 0;
        }
        job = name;
        wait = 0;
        try {
            plan.run();
        } catch (Exception | LinkageError failure) {
            failed(failure);
            return 0;
        }
        return 1;
    }

    private void tick(ServerTickEvent.Post event) {
        if (job == null) return;
        try {
            if (lookTag != null) {
                lookTick();
                return;
            }
            if (wait-- > 0) return;
            Step step = steps.poll();
            if (step == null) {
                job = null;
                return;
            }
            wait = STEP_TICKS;
            step.run();
        } catch (Exception | LinkageError failure) {
            failed(failure);
        }
    }

    private void failed(Throwable failure) {
        LOG.error("ETCHECK {} FAILED: {}", job, failure.toString(), failure);
        steps.clear();
        lookTag = null;
        job = null;
        try {
            if (actor != null) actor.leave();
        } catch (RuntimeException ignored) {
            // The failure above is the one that counts.
        }
        actor = null;
    }

    // ---- Alex's actions ---------------------------------------------------------------------------------------------

    private void planAct(MinecraftServer server) {
        ServerLevel level = server.overworld();
        steps.add(() -> {
            level.getChunk(0, 0);
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 8, 8);
            stone = new BlockPos(8, y, 8);
            slime = new BlockPos(9, y, 8);
            chest = new BlockPos(7, y, 8);
            for (BlockPos spot : List.of(stone, slime, chest)) {
                require(level.getBlockState(spot).isAir(), "the spot is not empty: " + spot);
                require(!level.getBlockState(spot.below()).isAir(), "no ground under " + spot);
            }
            actor = Actor.join(server, level, "Alex", 0);
            actor.player.gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
            actor.moveTo(level, 8.5D, y, 5.5D);
            actor.player.getInventory().setItem(0, new ItemStack(Items.STONE, 4));
            actor.player.getInventory().setItem(1, new ItemStack(Items.SLIME_BLOCK, 4));
            actor.player.getInventory().setItem(2, new ItemStack(Items.CHEST, 1));
            actor.player.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 7));
        });
        steps.add(() -> place(0, stone));
        steps.add(() -> place(1, slime));
        steps.add(() -> place(2, chest));
        steps.add(() -> {
            require(level.getBlockState(stone).is(Blocks.STONE), "Alex's stone was not placed");
            require(level.getBlockState(slime).is(Blocks.SLIME_BLOCK), "Alex's slime block was not placed");
            require(level.getBlockState(chest).is(Blocks.CHEST), "Alex's chest was not placed");
            actor.receive(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                    slime, Direction.UP, ++sequence));
        });
        steps.add(() -> {
            require(level.getBlockState(slime).isAir(), "Alex's slime block was not broken");
            actor.receive(new ServerboundSetCarriedItemPacket(8));
            useOn(chest, Vec3.atCenterOf(chest));
            require(actor.player.containerMenu != actor.player.inventoryMenu, "the chest did not open");
        });
        steps.add(() -> {
            AbstractContainerMenu menu = actor.player.containerMenu;
            int from = -1;
            for (int index = 0; index < menu.slots.size(); index++) {
                Slot slot = menu.getSlot(index);
                if (slot.container == actor.player.getInventory() && slot.getItem().is(Items.DIAMOND)) from = index;
            }
            require(from >= 0, "Alex has no diamonds");
            actor.receive(new ServerboundContainerClickPacket(menu.containerId, menu.getStateId(), from, 0,
                    ClickType.QUICK_MOVE, menu.getCarried().copy(), new Int2ObjectOpenHashMap<>()));
        });
        steps.add(() -> actor.receive(new ServerboundContainerClosePacket(actor.player.containerMenu.containerId)));
        steps.add(() -> {
            require(actor.player.containerMenu == actor.player.inventoryMenu, "the chest did not close");
            require(level.getBlockEntity(chest) instanceof Container store && store.countItem(Items.DIAMOND) == 7,
                    "the chest does not hold 7 diamonds");
            actor.leave();
            actor = null;
        });
        steps.add(() -> LOG.info("ETCHECK ACT DONE stone={} slime={} chest={}", spot(stone), spot(slime), spot(chest)));
    }

    private void place(int hotbarSlot, BlockPos target) {
        actor.receive(new ServerboundSetCarriedItemPacket(hotbarSlot));
        BlockPos ground = target.below();
        useOn(ground, Vec3.atBottomCenterOf(target));
    }

    private void useOn(BlockPos clicked, Vec3 where) {
        actor.receive(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
                new BlockHitResult(where, Direction.UP, clicked, false), ++sequence));
    }

    private static String spot(BlockPos position) {
        return position.getX() + "," + position.getY() + "," + position.getZ();
    }

    // ---- Steve's lookup ---------------------------------------------------------------------------------------------

    private void planLook(MinecraftServer server, String tag) {
        steps.add(() -> actor = Actor.join(server, server.overworld(), "Steve", 4));
        steps.add(() -> {
            actor.clear();
            lookLines.clear();
            lookTicks = 0;
            lookSettle = -1;
            lookTag = tag;
            server.getCommands().performPrefixedCommand(actor.player.createCommandSourceStack(), LOOKUP);
        });
    }

    /** Collects Steve's chat until the results header is there and half a second has passed, or the time is up. */
    private void lookTick() {
        actor.drain();
        lookLines.clear();
        for (Object message : actor.channel.outboundMessages()) {
            if (!(message instanceof ClientboundSystemChatPacket chat)) continue;
            String text = ChatFormatting.stripFormatting(chat.content().getString());
            for (String line : text.split("\n")) lookLines.add(line);
        }
        lookTicks++;
        if (lookSettle < 0 && lookLines.stream().anyMatch(line -> line.contains("Query: "))) lookSettle = STEP_TICKS;
        boolean late = lookTicks >= LOOK_LIMIT_TICKS;
        if (!late && (lookSettle < 0 || lookSettle-- > 0)) return;
        String tag = lookTag;
        for (String line : lookLines) LOG.info("ETCHECK LOOK {} | {}", tag, line);
        if (late) LOG.error("ETCHECK LOOK {} FAILED: no results header within {} ticks", tag, LOOK_LIMIT_TICKS);
        else LOG.info("ETCHECK LOOK {} END lines={}", tag, lookLines.size());
        lookTag = null;
        actor.leave();
        actor = null;
        job = null;
    }

    private static void require(boolean condition, String what) {
        if (!condition) throw new IllegalStateException(what);
    }

    // ---- a player without a game client -----------------------------------------------------------------------------

    /** A ServerPlayer in the server's player list, on an in-memory link. */
    private static final class Actor {
        private final ServerPlayer player;
        private final Connection connection;
        private final EmbeddedChannel channel;

        private Actor(ServerPlayer player, Connection connection, EmbeddedChannel channel) {
            this.player = player;
            this.connection = connection;
            this.channel = channel;
        }

        static Actor join(MinecraftServer server, ServerLevel level, String name, int operatorLevel) {
            UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
            CommonListenerCookie cookie = CommonListenerCookie.createInitial(new GameProfile(id, name), false);
            ServerPlayer player = new ServerPlayer(server, level, cookie.gameProfile(), cookie.clientInformation());
            Connection connection = new Connection(PacketFlow.SERVERBOUND) {
                @Override
                public void tick() {
                    super.tick();
                    player.resetLastActionTime();
                }

                @Override
                public boolean isMemoryConnection() {
                    return true;
                }

                @Override
                public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
                    super.send(packet, listener, flush);
                    if (packet instanceof ClientboundKeepAlivePacket keepAlive) {
                        player.connection.handleKeepAlive(new ServerboundKeepAlivePacket(keepAlive.getId()));
                    }
                }
            };
            EmbeddedChannel channel = new EmbeddedChannel(connection);
            NetworkRegistry.configureMockConnection(connection);
            server.getPlayerList().placeNewPlayer(connection, player, cookie);
            server.getConnection().getConnections().add(connection);
            if (operatorLevel > 0) {
                server.getPlayerList().getOps().add(new ServerOpListEntry(player.getGameProfile(), operatorLevel, false));
                server.getPlayerList().sendPlayerPermissionLevel(player);
            }
            Actor actor = new Actor(player, connection, channel);
            actor.acceptPosition();
            actor.clear();
            return actor;
        }

        /** What a game client does after the server moved its player: say yes, then report the new position. */
        private void acceptPosition() {
            drain();
            ClientboundPlayerPositionPacket last = null;
            for (Object message : channel.outboundMessages()) {
                if (message instanceof ClientboundPlayerPositionPacket position) last = position;
            }
            require(last != null, "the server sent no position to " + player.getGameProfile().getName());
            player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(last.getId()));
        }

        void moveTo(ServerLevel level, double x, double y, double z) {
            clear();
            player.teleportTo(level, x, y, z, 0.0F, 0.0F);
            acceptPosition();
            player.connection.resetPosition();
            receive(new ServerboundMovePlayerPacket.PosRot(player.getX(), player.getY(), player.getZ(),
                    player.getYRot(), player.getXRot(), true));
            clear();
        }

        void receive(Packet<?> packet) {
            channel.writeInbound(packet);
            channel.runPendingTasks();
            channel.runScheduledPendingTasks();
            channel.checkException();
        }

        void drain() {
            channel.runPendingTasks();
            channel.runScheduledPendingTasks();
            channel.flushOutbound();
        }

        void clear() {
            drain();
            channel.releaseOutbound();
        }

        void leave() {
            connection.disconnect(Component.literal("EventTrail Linux check is done with this player"));
        }
    }
}
