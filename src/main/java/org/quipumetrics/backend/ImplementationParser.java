package org.quipumetrics.backend;

import lombok.experimental.UtilityClass;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** SPEC 9.2: the server software behind a platform key, read from platformName and platformVersion. */
@UtilityClass
class ImplementationParser {

    private static final String UNKNOWN = "Unknown";

    // Only listed names are reported, so a made up string cannot invent a slice.
    private static final Map<String, String> NAMES = List.of("Paper", "PaperSpigot", "Spigot", "CraftBukkit",
                    "Purpur", "Folia", "Pufferfish", "Leaf", "Leaves", "Tuinity", "Airplane", "BungeeCord",
                    "Waterfall", "Travertine", "FlameCord", "HexaCord", "Velocity", "SpongeVanilla", "SpongeForge",
                    "PowerNukkitX", "Cloudburst", "Nukkit", "Quilt", "Pumpkin",
                    "Gale", "Luminol", "Lophine", "Canvas", "Plazma", "Kaiiju", "Mirai", "Petal", "Sakura",
                    "DivineMC", "ShreddedPaper", "MultiPaper", "TacoSpigot", "PandaSpigot", "SportPaper", "Akarin",
                    "Yatopia", "Mohist", "Arclight", "Magma", "CatServer", "XCord", "NullCordX", "Lightfall",
                    "Velocity-CTD")
            .stream().collect(Collectors.toMap(name -> name.toLowerCase(Locale.ROOT), Function.identity()));

    private static final Map<String, String> KEY_NAMES = Map.of("bukkit", "Bukkit", "sponge", "Sponge",
            "minestom", "Minestom", "nukkit", "Nukkit", "bungeecord", "BungeeCord", "velocity", "Velocity",
            "fabric", "Fabric", "forge", "Forge", "neoforge", "NeoForge", "other", "Other");

    private static final Pattern NAME = Pattern.compile(
            "(?<![a-z])(" + NAMES.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed())
                    .collect(Collectors.joining("|")) + "|bukkit)(?![a-z])", Pattern.CASE_INSENSITIVE);
    // "1.21.4-138-abc1234 (MC: 1.21.4)": Paper's build format. Forks that keep it count as Paper.
    private static final Pattern PAPER_BUILD = Pattern.compile(
            "\\d+(\\.\\d+){1,2}-(\\d+|DEV)-[\\w@/]+ \\(MC: [^)]*\\)");
    private static final Pattern BARE_VERSION = Pattern.compile(
            "v?\\d+(\\.\\d+)++([-+](SNAPSHOT|R0\\.1|alpha|beta|rc\\d*+|pre\\d*+))*+( \\(git-[^)]*\\))?");
    private static final Pattern MC = Pattern.compile("\\(MC: ([^)]+)\\)");
    private static final Pattern DOTTED = Pattern.compile("\\d+(\\.\\d+)++");
    // Platforms whose bare version string is the Minecraft version.
    private static final Set<String> BARE_IS_MINECRAFT = Set.of("bukkit", "fabric", "forge", "neoforge", "minestom");

    String parse(String platform, String version, String platformName) {
        if (platformName != null) {
            String known = NAMES.get(platformName.toLowerCase(Locale.ROOT));
            // Spigot and CraftBukkit both report "CraftBukkit", so only the version tells them apart.
            if (known != null && !known.equals("CraftBukkit")) return known;
        }
        return parse(platform, version);
    }

    String parse(String platform, String version) {
        if (version == null) return UNKNOWN;
        Matcher name = NAME.matcher(version);
        if (name.find()) return NAMES.getOrDefault(name.group(1).toLowerCase(Locale.ROOT), "CraftBukkit");
        if ("bukkit".equals(platform) && PAPER_BUILD.matcher(version).matches()) return "Paper";
        if (BARE_VERSION.matcher(version).matches()) return KEY_NAMES.getOrDefault(platform, UNKNOWN);
        return UNKNOWN;
    }

    /** The Minecraft version, or null for platforms whose version is not one: proxies and other. */
    String minecraft(String platform, String version) {
        String family = Platforms.family(platform);
        if (family.equals("proxy") || family.equals("other")) return null;
        if (version == null) return UNKNOWN;
        Matcher mc = MC.matcher(version);
        if (mc.find()) return mc.group(1).strip();
        if (!BARE_IS_MINECRAFT.contains(platform) || !BARE_VERSION.matcher(version).matches()) return UNKNOWN;
        Matcher dotted = DOTTED.matcher(version);
        return dotted.find() ? dotted.group() : UNKNOWN;
    }
}
