package org.quipumetrics.backend;

import lombok.experimental.UtilityClass;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** SPEC 9.2: the server software behind a platform key, read from platformVersion. */
@UtilityClass
class ImplementationParser {

    private static final String UNKNOWN = "Unknown";

    // Only listed names are reported, so a made up string cannot invent a slice.
    private static final Map<String, String> NAMES = List.of("Paper", "PaperSpigot", "Spigot", "CraftBukkit",
                    "Purpur", "Folia", "Pufferfish", "Leaf", "Leaves", "Tuinity", "Airplane", "BungeeCord",
                    "Waterfall", "Travertine", "FlameCord", "HexaCord", "Velocity", "SpongeVanilla", "SpongeForge",
                    "PowerNukkitX", "Cloudburst", "Nukkit", "Quilt", "Pumpkin")
            .stream().collect(Collectors.toMap(name -> name.toLowerCase(Locale.ROOT), Function.identity()));

    private static final Map<String, String> KEY_NAMES = Map.of("bukkit", "Bukkit", "sponge", "Sponge",
            "minestom", "Minestom", "nukkit", "Nukkit", "bungeecord", "BungeeCord", "velocity", "Velocity",
            "fabric", "Fabric", "forge", "Forge", "neoforge", "NeoForge", "other", "Other");

    private static final Pattern NAME = Pattern.compile(
            "(?<![a-z])(" + String.join("|", NAMES.keySet()) + "|bukkit)(?![a-z])", Pattern.CASE_INSENSITIVE);
    // "1.21.4-138-abc1234 (MC: 1.21.4)": Paper's build format. Forks that keep it count as Paper.
    private static final Pattern PAPER_BUILD = Pattern.compile(
            "\\d+(\\.\\d+){1,2}-(\\d+|DEV)-[\\w@/]+ \\(MC: [^)]*\\)");
    private static final Pattern BARE_VERSION = Pattern.compile(
            "v?\\d+(\\.\\d+)++([-+](SNAPSHOT|R0\\.1|alpha|beta|rc\\d*+|pre\\d*+))*+( \\(git-[^)]*\\))?");

    String parse(String platform, String version) {
        if (version == null) return UNKNOWN;
        Matcher name = NAME.matcher(version);
        if (name.find()) return NAMES.getOrDefault(name.group(1).toLowerCase(Locale.ROOT), "CraftBukkit");
        if ("bukkit".equals(platform) && PAPER_BUILD.matcher(version).matches()) return "Paper";
        if (BARE_VERSION.matcher(version).matches()) return KEY_NAMES.getOrDefault(platform, UNKNOWN);
        return UNKNOWN;
    }
}
