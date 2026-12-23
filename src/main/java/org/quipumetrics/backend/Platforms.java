package org.quipumetrics.backend;

import lombok.experimental.UtilityClass;

import java.util.List;
import java.util.Map;

/** SPEC 9 and 9.1: the platform keys and their families. */
@UtilityClass
class Platforms {

    private static final Map<String, String> FAMILIES = Map.of("bukkit", "server", "sponge", "server",
            "minestom", "server", "nukkit", "server", "bungeecord", "proxy", "velocity", "proxy",
            "fabric", "mod", "forge", "mod", "neoforge", "mod", "other", "other");

    boolean isKey(String platform) {
        return FAMILIES.containsKey(platform);
    }

    String family(String platform) {
        return FAMILIES.getOrDefault(platform, "other");
    }

    /** The keys of a family, empty for an unknown one. */
    List<String> members(String family) {
        return FAMILIES.keySet().stream().filter(key -> FAMILIES.get(key).equals(family)).toList();
    }
}
