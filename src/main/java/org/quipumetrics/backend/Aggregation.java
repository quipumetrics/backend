package org.quipumetrics.backend;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Value;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The submissions of one service in one window. */
class Aggregation {

    static final int MAX_LABELS = 200;
    static final List<String> BUILT_IN = List.of("$platform", "$platform_players", "$software", "$software_players",
            "$minecraft", "$country", "$online_mode", "$service_version", "$os", "$os_arch", "$core_count",
            "$java_version");
    static final Set<String> CHART_TYPES = Set.of("single_line", "simple_pie", "advanced_pie", "drilldown_pie",
            "simple_bar", "advanced_bar", "multi_line");
    static final Pattern CHART_ID = Pattern.compile("[a-z0-9_]{1,64}");
    // frugale: memory bound against label floods. Past it new labels count as "Other" and new charts are dropped.
    private static final int MAX_TRACKED = 200_000;
    private static final int MAX_LENGTH = 128;
    private static final String OTHER = "Other";
    private static final BigDecimal MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final Pattern JAVA_MAJOR = Pattern.compile("^(?:1\\.)?(\\d{1,4})");

    /** Keyed by platform, "$" plus a family, or "" being all of them together. */
    @Getter
    private final Map<String, Totals> platforms = new HashMap<>();
    private final Map<Chart, Map<Label, Long>> charts = new HashMap<>();
    private final Set<String> pairs = new HashSet<>();
    private final Map<String, String> chartTypes;
    private int tracked;

    /** chartTypes holds the registered custom charts, id to type. */
    Aggregation(Map<String, String> chartTypes) {
        this.chartTypes = chartTypes;
    }

    /** Throws on a malformed payload, before anything of it is counted. */
    void add(String platform, String serverUuid, String country, JsonNode payload) {
        long players = Math.max(0, payload.required("playerAmount").asLong());
        JsonNode service = payload.required("service");
        String family = Platforms.family(platform);
        String version = payload.required("platformVersion").asString();
        String software = ImplementationParser.parse(platform, version,
                payload.path("platformName").asString(null));

        List<Cell> cells = new ArrayList<>();
        cells.add(new Cell(platform, "$platform_players", family, platform, players));
        cells.add(new Cell(platform, "$software_players", platform, software, players));
        cells.add(one(platform, "$country", country == null ? "Unknown" : country, ""));
        cells.add(one(platform, "$online_mode", payload.required("onlineMode").asString(), ""));
        cells.add(one(platform, "$service_version", service.required("version").asString(), ""));
        cells.add(one(platform, "$os", payload.required("osName").asString(),
                payload.required("osVersion").asString()));
        cells.add(one(platform, "$os_arch", payload.required("osArch").asString(), ""));
        cells.add(one(platform, "$core_count", payload.required("coreCount").asString(), ""));
        String minecraft = ImplementationParser.minecraft(platform, version);
        if (minecraft != null) cells.add(one(platform, "$minecraft", minecraft, ""));
        JsonNode java = payload.get("javaVersion");
        if (java != null) {
            Matcher major = JAVA_MAJOR.matcher(java.asString());
            if (major.find()) cells.add(one(platform, "$java_version", major.group(1), ""));
        }
        for (JsonNode chart : service.required("charts")) addCustom(cells, platform, chart);

        // SPEC 9.3: these two count (host, platform key) pairs, not submissions.
        if (pairs.add(serverUuid + "/" + platform)) {
            cells.add(one(platform, "$platform", family, platform));
            cells.add(one(platform, "$software", platform, software));
        }
        cells.forEach(this::count);
        total(platform, serverUuid, players);
        total("$" + family, serverUuid, players);
        total("", serverUuid, players);
    }

    /** At most MAX_LABELS per platform and chart, the smallest ones folded into "Other". */
    List<Cell> cells() {
        List<Cell> result = new ArrayList<>();
        Comparator<Cell> highestFirst = Comparator.comparingLong(Cell::getValue).reversed()
                .thenComparing(Cell::getLabel).thenComparing(Cell::getSublabel);
        charts.forEach((chart, labels) -> {
            List<Cell> sorted = labels.entrySet().stream()
                    .map(e -> new Cell(chart.getPlatform(), chart.getId(), e.getKey().getLabel(),
                            e.getKey().getSublabel(), e.getValue()))
                    .sorted(highestFirst).toList();
            if (sorted.size() <= MAX_LABELS) {
                result.addAll(sorted);
                return;
            }
            Map<Label, Long> kept = new HashMap<>();
            for (int i = 0; i < sorted.size(); i++) {
                Cell cell = sorted.get(i);
                Label label = i < MAX_LABELS - 1 ? new Label(cell.getLabel(), cell.getSublabel()) : new Label(OTHER, "");
                kept.merge(label, cell.getValue(), Aggregation::saturatedAdd);
            }
            kept.forEach((label, value) -> result.add(
                    new Cell(chart.getPlatform(), chart.getId(), label.getLabel(), label.getSublabel(), value)));
        });
        return result;
    }

    // Unregistered charts and data not shaped like the registered type are skipped, alone.
    private void addCustom(List<Cell> cells, String platform, JsonNode chart) {
        String id = chart.required("chartId").asString();
        if (!CHART_ID.matcher(id).matches()) throw new IllegalArgumentException("bad chart id");
        JsonNode data = chart.required("data");
        String type = chartTypes.get(id);
        if (type == null || !fits(type, data)) return;
        if (type.equals("single_line")) {
            cells.add(new Cell(platform, id, "", "", number(data.get("value"))));
            return;
        }
        if (type.equals("simple_pie")) {
            cells.add(one(platform, id, data.get("value").asString(), ""));
            return;
        }
        for (Map.Entry<String, JsonNode> entry : data.get("values").properties()) {
            String label = entry.getKey();
            JsonNode value = entry.getValue();
            if (value.isObject()) {
                for (Map.Entry<String, JsonNode> sub : value.properties())
                    cells.add(new Cell(platform, id, label, sub.getKey(), number(sub.getValue())));
            } else if (value.isArray()) {
                for (int i = 0; i < value.size(); i++)
                    cells.add(new Cell(platform, id, label, String.valueOf(i), number(value.get(i))));
            } else {
                cells.add(new Cell(platform, id, label, "", number(value)));
            }
        }
    }

    private static boolean fits(String type, JsonNode data) {
        if (type.equals("single_line")) return data.path("value").isNumber();
        if (type.equals("simple_pie")) return data.path("value").isString();
        JsonNode values = data.path("values");
        if (!values.isObject()) return false;
        for (JsonNode value : values) {
            boolean fits = switch (type) {
                case "drilldown_pie" -> value.isObject() && numbers(value);
                case "advanced_bar" -> value.isArray() && numbers(value);
                default -> value.isNumber();
            };
            if (!fits) return false;
        }
        return true;
    }

    private static boolean numbers(JsonNode node) {
        for (JsonNode item : node)
            if (!item.isNumber()) return false;
        return true;
    }

    private void count(Cell cell) {
        Chart chart = new Chart(cell.getPlatform(), cell.getChart());
        Map<Label, Long> labels = charts.get(chart);
        if (labels == null) {
            if (tracked >= MAX_TRACKED) return;
            labels = new HashMap<>();
            charts.put(chart, labels);
        }
        Label label = new Label(clean(cell.getLabel()), clean(cell.getSublabel()));
        if (!labels.containsKey(label)) {
            if (tracked >= MAX_TRACKED) label = new Label(OTHER, "");
            else tracked++;
        }
        labels.merge(label, cell.getValue(), Aggregation::saturatedAdd);
    }

    private void total(String platform, String serverUuid, long players) {
        Totals totals = platforms.computeIfAbsent(platform, key -> new Totals());
        totals.hosts.add(serverUuid);
        totals.submissions++;
        totals.players = saturatedAdd(totals.players, players);
    }

    private static Cell one(String platform, String chart, String label, String sublabel) {
        return new Cell(platform, chart, label, sublabel, 1);
    }

    private static long number(JsonNode node) {
        return node.decimalValue().max(MIN).min(MAX).longValue();
    }

    static long saturatedAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0) return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        return sum;
    }

    // Truncates to the column and replaces lone surrogates, which would collide once encoded.
    private static String clean(String text) {
        if (text.codePointCount(0, text.length()) > MAX_LENGTH)
            text = text.substring(0, text.offsetByCodePoints(0, MAX_LENGTH));
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    @Value
    static class Cell {
        String platform;
        String chart;
        String label;
        String sublabel;
        long value;
    }

    @Value
    private static class Chart {
        String platform;
        String id;
    }

    @Value
    private static class Label {
        String label;
        String sublabel;
    }

    @Getter
    static class Totals {
        @Getter(AccessLevel.NONE)
        private final Set<String> hosts = new HashSet<>();
        private long submissions;
        private long players;

        int getHosts() {
            return hosts.size();
        }
    }
}
