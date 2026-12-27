package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.commands.presentation.StatusFrame;
import io.github.betapetey.eventtrail.inventory.optional.InstalledMods;
import io.github.betapetey.eventtrail.inventory.optional.InstalledMods.Mod;
import io.github.betapetey.eventtrail.inventory.optional.InstalledMods.Off;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The text of /eventtrail mods, and the status's one line about mods. */
final class ModsPage {
    /** The status names at most this many mods, so that its heading stays in the chat. */
    static final int MOST_NAMED_IN_THE_STATUS = 10;
    /** With more mods off, each only gets its name, its version and the reason. */
    static final int MOST_EXPLAINED = 4;
    private static final int MOST_NAMED_WITH_LEFT_OUT_ACTIONS = 10;
    /** A game client keeps 100 lines of chat, and the heading has to be one of them. */
    private static final int MOST_CHAT_LINES = 99;
    /** A line of chat has 320 pixels, and hardly a letter is wider than six. */
    private static final int LETTERS_IN_A_CHAT_LINE = 52;
    /** The versions in the running lists are cut to the first of these lengths that fits. */
    private static final int[] VERSION_LENGTHS = {64, 32, 24, 20, 16, 12};
    private static final String IN_THE_MAINTENANCE_STATUS = ": /eventtrail maintenance status";

    private ModsPage() {
    }

    /** If there's no room for a line of its own for each mod that's off, the last of them share lines by their reason. */
    static List<String> lines(List<Mod> mods) {
        List<Mod> troubled = troubled(mods);
        int shortest = VERSION_LENGTHS[VERSION_LENGTHS.length - 1];
        int withOwnLine = troubled.size();
        while (withOwnLine > 0 && !fits(page(mods, troubled, withOwnLine, shortest))) withOwnLine--;
        for (int longest : VERSION_LENGTHS) {
            List<String> page = page(mods, troubled, withOwnLine, longest);
            if (longest == shortest || fits(page)) return page;
        }
        throw new AssertionError("the shortest length always gives a page");
    }

    private static List<String> page(List<Mod> mods, List<Mod> troubled, int withOwnLine, int longestVersion) {
        List<String> lines = new ArrayList<>();
        boolean explained = troubled.size() <= MOST_EXPLAINED;
        for (Mod mod : troubled.subList(0, withOwnLine)) {
            lines.add(explained ? problem(mod) : "§f" + mod.name() + " " + mod.version() + "§7: " + offAndWhy(mod) + ".");
        }
        Map<String, List<Mod>> byReason = new LinkedHashMap<>();
        for (Mod mod : troubled.subList(withOwnLine, troubled.size())) {
            byReason.computeIfAbsent(offAndWhy(mod), reason -> new ArrayList<>()).add(mod);
        }
        byReason.forEach((reason, same) ->
                lines.add("§7Also " + reason + " (" + same.size() + "): §f" + names(same, longestVersion)));
        if (!troubled.isEmpty()) {
            lines.add(StatusFrame.REPORT);
            lines.add((explained && byReason.isEmpty() ? "§8Technical details" : "§8What isn't logged, and technical details")
                    + IN_THE_MAINTENANCE_STATUS);
        }
        List<Mod> fine = mods.stream().filter(Mod::isFine).toList();
        if (mods.isEmpty()) {
            lines.add("§7EventTrail has no support of its own for any mod on this server.");
        } else {
            lines.add("§7In use (" + fine.size() + ")" + (fine.isEmpty() ? "" : ": §f" + names(fine, longestVersion)));
        }
        lines.addAll(leftOut(mods));
        lines.add("§7A mod that isn't in this list can still be logged. The list only has the mods that EventTrail has its own support for.");
        return List.copyOf(StatusFrame.around(StatusFrame.MODS, lines));
    }

    /** For the maintenance status: each mod that's off, with what isn't logged. The page only has room for that with a few of them. */
    static List<String> explanations(List<Mod> mods) {
        List<Mod> troubled = troubled(mods);
        if (troubled.isEmpty()) return List.of();
        List<String> lines = new ArrayList<>(troubled.size() + 1);
        lines.add("§7Mods that are off or partly off:");
        for (Mod mod : troubled) lines.add("§8 - " + problem(mod));
        return List.copyOf(lines);
    }

    /** For example "Mods: 22 in use, off: Create. /eventtrail mods says why." */
    static String statusLine(List<Mod> mods) {
        List<String> off = troubled(mods).stream().map(mod -> mod.name() + (mod.isAllOff() ? "" : " (partly)")).toList();
        String inUse = "§7Mods: §f" + (mods.size() - off.size()) + " in use";
        if (mods.isEmpty()) return inUse + "§7. /eventtrail mods says what that means.";
        if (off.isEmpty()) return inUse + "§7. /eventtrail mods lists them.";
        String named = String.join(", ", off.subList(0, Math.min(off.size(), MOST_NAMED_IN_THE_STATUS)));
        int more = off.size() - MOST_NAMED_IN_THE_STATUS;
        return inUse + ", §eoff: " + named + (more > 0 ? " and " + more + " more" : "") + "§7. /eventtrail mods says why.";
    }

    /** Those with nothing left in use come first. */
    private static List<Mod> troubled(List<Mod> mods) {
        return mods.stream().filter(mod -> !mod.isFine()).sorted(Comparator.comparing(mod -> !mod.isAllOff())).toList();
    }

    private static String offOrPartly(Mod mod) {
        return mod.isAllOff() ? "§coff§7" : "§epartly off§7";
    }

    /** The first sentence of each reason. The others say what an admin can do or needn't worry about. */
    private static String offAndWhy(Mod mod) {
        return offOrPartly(mod) + ", " + mod.off().stream().map(Off::why)
                .map(why -> why.contains(". ") ? why.substring(0, why.indexOf(". ")) : why)
                .distinct().collect(Collectors.joining("; "));
    }

    private static String problem(Mod mod) {
        StringBuilder line = new StringBuilder("§f" + mod.name() + " " + mod.version() + "§7: " + offOrPartly(mod));
        String parts = mod.off().stream().map(Off::part).filter(part -> !part.isEmpty()).collect(Collectors.joining(", "));
        if (!mod.isAllOff() && !parts.isEmpty()) line.append(" (").append(parts).append(')');
        line.append('.');
        // First what's missing: "nothing" would be wrong before or after it.
        List<Off> inOrder = mod.off().stream().sorted(Comparator.comparing(ModsPage::isNothingBut)).toList();
        boolean nothingMissing = isNothingBut(inOrder.getFirst());
        // Parts that are off for the same reason share one sentence.
        Map<String, List<Off>> byReason = new LinkedHashMap<>();
        for (Off off : inOrder) byReason.computeIfAbsent(off.why(), why -> new ArrayList<>()).add(off);
        byReason.forEach((why, parted) -> line.append(notLogged(parted, nothingMissing)).append(" Why: ").append(why).append('.'));
        return line.toString();
    }

    private static boolean isNothingBut(Off off) {
        return off.missing().startsWith(InstalledMods.NOTHING_BUT);
    }

    private static String notLogged(List<Off> parts, boolean nothingMissing) {
        String missing = parts.stream().filter(off -> nothingMissing || !isNothingBut(off)).map(Off::missing).distinct()
                .collect(Collectors.joining("; "));
        String also = nothingMissing ? "" : parts.stream().filter(ModsPage::isNothingBut)
                .map(off -> " Also, " + off.missing().substring(InstalledMods.NOTHING_BUT.length()) + ".").collect(Collectors.joining());
        return (missing.isEmpty() ? "" : " Not logged: " + missing + ".") + also;
    }

    private static boolean fits(List<String> page) {
        return page.stream().mapToInt(ModsPage::chatLines).sum() <= MOST_CHAT_LINES;
    }

    /** At most this many lines of chat. The game breaks a line at its last space, and a longer word anywhere. */
    private static int chatLines(String text) {
        int lines = 1;
        int used = 0;
        for (String word : text.replaceAll("§.", "").split(" ")) {
            if (used > 0 && used + 1 + word.length() <= LETTERS_IN_A_CHAT_LINE) {
                used += 1 + word.length();
                continue;
            }
            if (used > 0) lines++;
            lines += Math.max(0, word.length() - 1) / LETTERS_IN_A_CHAT_LINE;
            used = Math.max(0, word.length() - 1) % LETTERS_IN_A_CHAT_LINE + 1;
        }
        return lines;
    }

    private static String names(List<Mod> mods, int longestVersion) {
        return mods.stream().map(mod -> mod.name() + " " + shortened(mod.version(), longestVersion)).collect(Collectors.joining(", "));
    }

    private static String shortened(String version, int longest) {
        return version.length() <= longest ? version : version.substring(0, longest - 3) + "...";
    }

    /** A mod can be in use and still have single actions that couldn't be logged. */
    private static List<String> leftOut(List<Mod> mods) {
        List<Mod> some = mods.stream().filter(mod -> mod.skipped() > 0L)
                .sorted(Comparator.comparingLong(Mod::skipped).reversed()).toList();
        if (some.isEmpty()) return List.of();
        String named = some.stream().limit(MOST_NAMED_WITH_LEFT_OUT_ACTIONS).map(mod -> mod.name() + " " + mod.skipped())
                .collect(Collectors.joining(", "));
        int more = some.size() - MOST_NAMED_WITH_LEFT_OUT_ACTIONS;
        return List.of("§7Single actions not logged since the start: §f" + named + (more > 0 ? " and " + more + " more mods" : "") + "§7.");
    }
}
