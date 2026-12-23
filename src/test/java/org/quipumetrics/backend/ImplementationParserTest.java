package org.quipumetrics.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ImplementationParserTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            bukkit     | git-Paper-196 (MC: 1.21.1)                      | Paper
            bukkit     | 1.21.4-138-abc (MC: 1.21.4)                     | Paper
            bukkit     | 1.21.4-138-main@e5b2e8a (MC: 1.21.4)            | Paper
            bukkit     | git-Spigot-2e02a55-0a7b6b5 (MC: 1.20.4)         | Spigot
            bukkit     | 4344-Spigot-2e02a55-0a7b6b5 (MC: 1.21.3)        | Spigot
            bukkit     | git-PaperSpigot-445 (MC: 1.8.8)                 | PaperSpigot
            bukkit     | git-Purpur-2402 (MC: 1.21.4)                    | Purpur
            bukkit     | git-Folia-12 (MC: 1.21.4)                       | Folia
            bukkit     | git-Bukkit-7d2d6b4 (MC: 1.8.8)                  | CraftBukkit
            bukkit     | 1.21.4                                          | Bukkit
            bungeecord | git:Waterfall-Bootstrap:1.21-R0.1-SNAPSHOT:a:5  | Waterfall
            bungeecord | git:BungeeCord-Bootstrap:1.21-R0.1-SNAPSHOT:a:1 | BungeeCord
            velocity   | 3.4.0-SNAPSHOT (git-a1b2c3d4-b512)              | Velocity
            fabric     | 1.21.4                                          | Fabric
            neoforge   | 21.1.77-beta                                    | NeoForge
            other      | Pumpkin 0.1.0-dev                               | Pumpkin
            bukkit     | git-Newspaper-1 (MC: 1.21)                      | Unknown
            fabric     | whatever                                        | Unknown
            nope       | 1.0                                             | Unknown
            """)
    void parses(String platform, String version, String expected) {
        assertEquals(expected, ImplementationParser.parse(platform, version));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            bukkit     | 1.21.4-138-abc (MC: 1.21.4)              | Purpur       | Purpur
            bukkit     | 1.21.4-138-abc (MC: 1.21.4)              | pUrPuR       | Purpur
            bukkit     | git-Spigot-2e02a55-0a7b6b5 (MC: 1.20.4)  | CraftBukkit  | Spigot
            bukkit     | 1.21.4-138-abc (MC: 1.21.4)              | MyFork       | Paper
            bukkit     | 1.21.4-138-abc (MC: 1.21.4)              | Purpur fork  | Paper
            bukkit     | git-Purpur-2402 (MC: 1.21.4)             | null         | Purpur
            velocity   | 3.4.0-SNAPSHOT (git-a1b2c3d4-b512)       | Velocity-CTD | Velocity-CTD
            velocity   | Velocity-CTD 3.4.0                       | null         | Velocity-CTD
            """)
    void prefersTheReportedName(String platform, String version, String name, String expected) {
        assertEquals(expected, ImplementationParser.parse(platform, version, name));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            bukkit     | git-Paper-196 (MC: 1.21.1)      | 1.21.1
            sponge     | 1.21.4-12.0.2 (MC: 1.21.4)      | 1.21.4
            nukkit     | 1.0 (MC: 1.20)                  | 1.20
            bukkit     | 1.21.4-R0.1-SNAPSHOT            | 1.21.4
            fabric     | 1.21.4                          | 1.21.4
            forge      | 1.20.1                          | 1.20.1
            neoforge   | 1.21.1                          | 1.21.1
            minestom   | v1.21                           | 1.21
            sponge     | 1.21.4                          | Unknown
            nukkit     | 1.0                             | Unknown
            bukkit     | git-Bukkit-7d2d6b4              | Unknown
            fabric     | whatever                        | Unknown
            bungeecord | 1.21 (MC: 1.21)                 | null
            velocity   | 3.4.0-SNAPSHOT (git-a1b2c3d4)   | null
            other      | 1.21.4                          | null
            """)
    void readsTheMinecraftVersion(String platform, String version, String expected) {
        assertEquals(expected, ImplementationParser.minecraft(platform, version));
    }

    @Test
    void neverThrows() {
        assertEquals("Unknown", ImplementationParser.parse("bukkit", null));
        assertEquals("Unknown", ImplementationParser.parse("bukkit", ""));
        assertEquals("Unknown", ImplementationParser.parse("bukkit", "1" + ".1".repeat(127) + "x"));
        assertEquals("Unknown", ImplementationParser.parse("bukkit", "1.0" + "-rc1".repeat(60) + "x"));
    }
}
