package org.quipumetrics.backend;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AggregationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HOST = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_HOST = "22222222-2222-4222-8222-222222222222";

    private final Aggregation aggregation = new Aggregation(Map.of("text", "simple_pie", "line", "single_line",
            "flat", "advanced_pie", "nested", "drilldown_pie", "bars", "advanced_bar", "huge", "single_line",
            "many", "simple_bar", "long", "simple_pie", "c", "simple_pie"));

    static String payload(int players, String version, String java, String charts) {
        return """
                {"playerAmount":%d,"onlineMode":1,"platformVersion":"%s",%s"osName":"Linux","osArch":"amd64",
                "osVersion":"6.1","coreCount":8,"service":{"id":1,"version":"1.0","charts":[%s]}}"""
                .formatted(players, version, java == null ? "" : "\"javaVersion\":\"" + java + "\",", charts);
    }

    @Test
    void countsHostsPairsAndPlayers() {
        add("bukkit", HOST, payload(10, "git-Paper-1", "1.8.0_402", ""));
        add("bukkit", HOST, payload(5, "git-Paper-1", "21.0.4", ""));
        add("velocity", HOST, payload(-1, "3.4.0", null, ""));
        add("bukkit", OTHER_HOST, payload(1, "git-Purpur-1", "21", ""));

        assertTotals("bukkit", 2, 3, 16);
        assertTotals("velocity", 1, 1, 0);
        assertTotals("", 2, 4, 16);
        assertEquals(2, value("$platform", "server", "bukkit"));
        assertEquals(1, value("$platform", "proxy", "velocity"));
        assertEquals(1, value("$software", "bukkit", "Paper"));
        assertEquals(1, value("$software", "bukkit", "Purpur"));
        assertEquals(16, value("$platform_players", "server", "bukkit"));
        assertEquals(15, value("$software_players", "bukkit", "Paper"));
        assertEquals(1, value("$java_version", "8", ""));
        assertEquals(2, value("$java_version", "21", ""));
        assertEquals(4, value("$country", "Unknown", ""));
        assertEquals(4, value("$online_mode", "1", ""));
        assertEquals(4, value("$service_version", "1.0", ""));
        assertEquals(4, value("$os", "Linux", "6.1"));
        assertEquals(4, value("$os_arch", "amd64", ""));
        assertEquals(4, value("$core_count", "8", ""));
        assertEquals(3, value("$minecraft", "Unknown", ""));
    }

    @Test
    void skipsUnregisteredAndMismatchedChartsAlone() {
        add("bukkit", HOST, payload(2, "x", null, """
                {"chartId":"nope","data":{"value":1}},
                {"chartId":"line","data":{"value":"a"}},
                {"chartId":"text","data":{"value":1}},
                {"chartId":"flat","data":{"values":{"a":1,"b":"no"}}},
                {"chartId":"nested","data":{"values":{"a":1}}},
                {"chartId":"bars","data":{"values":{"a":{"b":1}}}},
                {"chartId":"many","data":{"value":1}},
                {"chartId":"huge","data":{"value":7}}"""));

        for (String chart : new String[]{"nope", "line", "text", "flat", "nested", "bars", "many"})
            assertEquals(List.of(), cells(chart));
        assertEquals(7, value("huge", "", ""));
        assertTotals("", 1, 1, 2);
        assertTotals("$server", 1, 1, 2);
    }

    @Test
    void aggregatesEveryChartShape() {
        String charts = """
                {"chartId":"text","data":{"value":"es"}},
                {"chartId":"line","data":{"value":4}},
                {"chartId":"flat","data":{"values":{"a":2}}},
                {"chartId":"nested","data":{"values":{"sql":{"mariadb":3}}}},
                {"chartId":"bars","data":{"values":{"week":[5,6]}}},
                {"chartId":"huge","data":{"value":99999999999999999999999999}}""";
        add("bukkit", HOST, payload(1, "git-Paper-1", null, charts));
        add("bukkit", HOST, payload(1, "git-Paper-1", null, charts));

        assertEquals(2, value("text", "es", ""));
        assertEquals(8, value("line", "", ""));
        assertEquals(4, value("flat", "a", ""));
        assertEquals(6, value("nested", "sql", "mariadb"));
        assertEquals(10, value("bars", "week", "0"));
        assertEquals(12, value("bars", "week", "1"));
        assertEquals(Long.MAX_VALUE, value("huge", "", ""));
    }

    @Test
    void foldsAndTruncatesLabels() {
        String values = IntStream.rangeClosed(1, 300).mapToObj(i -> "\"k" + i + "\":" + i)
                .collect(Collectors.joining(","));
        add("bukkit", HOST, payload(1, "x", null, "{\"chartId\":\"many\",\"data\":{\"values\":{" + values + "}}},"
                + "{\"chartId\":\"long\",\"data\":{\"value\":\"" + "y".repeat(500) + "\"}}"));

        List<Aggregation.Cell> many = cells("many");
        assertEquals(Aggregation.MAX_LABELS, many.size());
        assertEquals(300 * 301 / 2, many.stream().mapToLong(Aggregation.Cell::getValue).sum());
        assertEquals(101 * 102 / 2, value("many", "Other", ""));
        assertEquals(1, value("long", "y".repeat(128), ""));
    }

    @Test
    void leavesNoTraceOfAMalformedRow() {
        String broken = payload(3, "x", null, "{\"chartId\":\"c\"}");
        assertThrows(RuntimeException.class, () -> add("bukkit", HOST, broken));
        assertThrows(RuntimeException.class, () -> add("bukkit", HOST, "{}"));
        assertEquals(0, aggregation.getPlatforms().size());
        assertEquals(0, aggregation.cells().size());
    }

    // Lone surrogates encode as "?", so they must merge before reaching the unique key.
    @Test
    void mergesLabelsThatEncodeAlike() {
        for (String label : new String[]{"\\udc00", "?"})
            add("bukkit", HOST, payload(1, "x", null, "{\"chartId\":\"c\",\"data\":{\"value\":\"" + label + "\"}}"));
        assertEquals(2, value("c", "?", ""));
    }

    private void add(String platform, String host, String payload) {
        aggregation.add(platform, host, null, JSON.readTree(payload));
    }

    private void assertTotals(String platform, int hosts, int submissions, int players) {
        Aggregation.Totals totals = aggregation.getPlatforms().get(platform);
        assertEquals(hosts, totals.getHosts());
        assertEquals(submissions, totals.getSubmissions());
        assertEquals(players, totals.getPlayers());
    }

    private List<Aggregation.Cell> cells(String chart) {
        return aggregation.cells().stream().filter(c -> c.getChart().equals(chart)).toList();
    }

    private long value(String chart, String label, String sublabel) {
        return cells(chart).stream().filter(c -> c.getLabel().equals(label) && c.getSublabel().equals(sublabel))
                .mapToLong(Aggregation.Cell::getValue).sum();
    }
}
