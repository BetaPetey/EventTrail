package io.github.betapetey.eventtrail.events.location.sable;

import dev.ryanhcode.sable.companion.math.Pose3d;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.LoadingModList;
import org.apache.logging.log4j.LogManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Whether somebody has read the installed Sable. Another version may keep every name and mean something else by it, and a
 * place on a ship would then be wrong without a sign. So the six classes that decide such a place must be, byte for byte, the
 * ones that were read, and its pose must answer as it did. Their bytes come from Sable's own mod file; none of them is loaded
 * for that. Anything missing, unreadable or different is "not read".
 */
public final class SableRead {
    /** Sable 2.0.5 and 2.0.6 have the same bytes. 2.0.7 has another ServerLevelPlot: only what it writes to disk differs. */
    static final Map<String, String> CLASSES = new LinkedHashMap<>();
    static {
        CLASSES.put("api/sublevel/SubLevelContainer", "b80934d4a48fe234dfc59d5fec78d511628e6c0ab9152e8359440cf454684ad5");
        CLASSES.put("api/sublevel/ServerSubLevelContainer", "9084f5ec3a334322c3a05392c568af8778e952a6a43a1abcd5cecfd66b6deabb");
        CLASSES.put("sublevel/SubLevel", "160aa58d14ae277470fc6b6afe85a6fc2a57899f97a2e37d9433d8522bbdf677");
        CLASSES.put("sublevel/ServerSubLevel", "033eff21106f748c94b4dc51426a450398392a2e896a9ba7095a7ce4270b9119");
        CLASSES.put("sublevel/plot/LevelPlot", "a9c45a8d468ab91af1bd15f8696dbc66a89c1af7b0ceedec2b8f34484aafe310");
        CLASSES.put("sublevel/plot/ServerLevelPlot", "974465a85e34c975abb64a2aef842d759283b7dc027407a41edf12f33b3b6643"
                + ", 7cc5fbad8fa621c4f6df35731e9da7e2ac865e1a98c392d1c47135b9dd7073ad");
    }

    /** The bytes of a file in Sable's jar; null when it has none. */
    @FunctionalInterface interface Source {
        byte[] bytes(String resource) throws Exception;
    }

    /** Asked once: the installed mod files do not change while the game runs. */
    private static final class Installed {
        private static final String UNREAD = unread(SableRead::installed, SableRead::poseAnswersAsRead);
    }

    private SableRead() { }

    /** Null when the installed Sable has been read; else what differs or could not be told. */
    static String unread() {
        return Installed.UNREAD;
    }

    static String unread(Source source, BooleanSupplier pose) {
        String at = "Sable";
        try {
            for (var read : CLASSES.entrySet()) {
                at = read.getKey();
                byte[] bytes = source.bytes("dev/ryanhcode/sable/" + at + ".class");
                if (bytes == null) return at + " is missing";
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                if (!read.getValue().contains(hash)) return at + " is not the one that was read";
            }
            at = "Pose3d";
            return pose.getAsBoolean() ? null : at + " gives another place";
        } catch (Exception | LinkageError failure) {
            return at + " could not be read (" + failure.getClass().getSimpleName() + ")";
        }
    }

    private static byte[] installed(String resource) throws Exception {
        LoadingModList mods = LoadingModList.get();
        var file = mods == null ? null : mods.getModFileById("sable");
        Path path = file == null ? null : file.getFile().findResource(resource);
        return path == null || !Files.isRegularFile(path) ? null : Files.readAllBytes(path);
    }

    /**
     * Pose3d lies in a library inside Sable's jar, so it is asked instead. One step along each axis from the pivot, sized 2, 3
     * and 4, turned a quarter about x and then a quarter about y, is 3 east, 4 down and 2 north of the ship's place.
     */
    static boolean poseAnswersAsRead() {
        return poseAnswersAsRead((pose, point) -> new Pose3d(pose).transformPosition(point));
    }

    static boolean poseAnswersAsRead(BiFunction<Pose3d, Vec3, Vec3> place) {
        var pose = new Pose3d();
        pose.position().set(100.5, 70.5, 200.5);
        pose.rotationPoint().set(20_481_032.5, 128.5, 20_483_080.5);
        pose.scale().set(2, 3, 4);
        pose.orientation().rotateY(Math.PI / 2).rotateX(Math.PI / 2);
        return place.apply(pose, new Vec3(20_481_033.5, 129.5, 20_483_081.5)).distanceTo(new Vec3(103.5, 66.5, 198.5)) < 1.0e-6;
    }

    /** One line at the start when nobody has read the installed Sable. */
    public static void warnIfUnread() {
        if (unread() == null) return;
        String version = LoadingModList.get().getMods().stream().filter(mod -> "sable".equals(mod.getModId()))
                .map(mod -> mod.getVersion().toString()).findFirst().orElse("unknown");
        warn(LogManager.getLogger("eventtrail")::warn, version);
    }

    static void warn(Consumer<String> log, String version) {
        log.accept("EventTrail hasn't been checked against this version of Sable (" + version + "). What happens at blocks on"
                + " flying ships isn't logged, nor is anything done to blocks, containers or creatures where X or Z is at least"
                + " 10 million blocks from zero. Everything else is. Update EventTrail when a version for it is out.");
    }
}
