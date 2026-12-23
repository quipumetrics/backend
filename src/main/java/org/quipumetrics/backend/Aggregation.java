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
    // frugale: memory bound against label floods. Past it new labels count as "Other" and new charts are dropped.
    private static final int MAX_TRACKED = 200_000;
    private static final int MAX_LENGTH = 128;
    private static final String OTHER = "Other";
    private static final BigDecimal MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final Pattern CHART_ID = Pattern.compile("[a-z0-9_]{1,64}");
    private static final Pattern JAVA_MAJOR = Pattern.compile("^(?:1\\.)?(\\d{1,4})");

    /** Keyed by platform, "" being all of them together. */
    @Getter
    private final Map<String, Totals> platforms = new HashMap<>();
    private final Map<String, Map<Label, Long>> charts = new HashMap<>();
    private final Set<String> pairs = new HashSet<>();
    private int tracked;

    /** Throws on a malformed payload, before anything of it is counted. */
    void add(String platform, String serverUuid, String country, JsonNode payload) {
        long players = Math.max(0, payload.required("playerAmount").asLong());
        JsonNode service = payload.required("service");
        String family = family(platform);
        String software = ImplementationParser.parse(platform, payload.required("platformVersion").asString());

        List<Cell> cells = new ArrayList<>();
        cells.add(new Cell("$platform_players", family, platform, players));
        cells.add(new Cell("$software_players", platform, software, players));
        cells.add(one("$country", country == null ? "Unknown" : country, ""));
        cells.add(one("$online_mode", payload.required("onlineMode").asString(), ""));
        cells.add(one("$service_version", service.required("version").asString(), ""));
        cells.add(one("$os", payload.required("osName").asString(), payload.required("osVersion").asString()));
        cells.add(one("$os_arch", payload.required("osArch").asString(), ""));
        cells.add(one("$core_count", payload.required("coreCount").asString(), ""));
        JsonNode java = payload.get("javaVersion");
        if (java != null) {
            Matcher major = JAVA_MAJOR.matcher(java.asString());
            if (major.find()) cells.add(one("$java_version", major.group(1), ""));
        }
        for (JsonNode chart : service.required("charts")) addCustom(cells, chart);

        // SPEC 9.3: these two count (host, platform key) pairs, not submissions.
        if (pairs.add(serverUuid + "/" + platform)) {
            cells.add(one("$platform", family, platform));
            cells.add(one("$software", platform, software));
        }
        cells.forEach(this::count);
        total(platform, serverUuid, players);
        total("", serverUuid, players);
    }

    /** At most MAX_LABELS per chart, the smallest ones folded into "Other". */
    List<Cell> cells() {
        List<Cell> result = new ArrayList<>();
        Comparator<Cell> highestFirst = Comparator.comparingLong(Cell::getValue).reversed()
                .thenComparing(Cell::getLabel).thenComparing(Cell::getSublabel);
        charts.forEach((chart, labels) -> {
            List<Cell> sorted = labels.entrySet().stream()
                    .map(e -> new Cell(chart, e.getKey().getLabel(), e.getKey().getSublabel(), e.getValue()))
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
            kept.forEach((label, value) -> result.add(new Cell(chart, label.getLabel(), label.getSublabel(), value)));
        });
        return result;
    }

    private void addCustom(List<Cell> cells, JsonNode chart) {
        String id = chart.required("chartId").asString();
        if (!CHART_ID.matcher(id).matches()) throw new IllegalArgumentException("bad chart id");
        JsonNode data = chart.required("data");
        JsonNode single = data.get("value");
        if (single != null) {
            cells.add(single.isString() ? one(id, single.asString(), "") : new Cell(id, "", "", number(single)));
            return;
        }
        for (Map.Entry<String, JsonNode> entry : data.required("values").properties()) {
            String label = entry.getKey();
            JsonNode value = entry.getValue();
            if (value.isObject()) {
                for (Map.Entry<String, JsonNode> sub : value.properties())
                    cells.add(new Cell(id, label, sub.getKey(), number(sub.getValue())));
            } else if (value.isArray()) {
                for (int i = 0; i < value.size(); i++)
                    cells.add(new Cell(id, label, String.valueOf(i), number(value.get(i))));
            } else {
                cells.add(new Cell(id, label, "", number(value)));
            }
        }
    }

    private void count(Cell cell) {
        Map<Label, Long> labels = charts.get(cell.getChart());
        if (labels == null) {
            if (tracked >= MAX_TRACKED) return;
            labels = new HashMap<>();
            charts.put(cell.getChart(), labels);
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

    private static Cell one(String chart, String label, String sublabel) {
        return new Cell(chart, label, sublabel, 1);
    }

    private static String family(String platform) {
        return switch (platform) {
            case "bukkit", "sponge", "minestom", "nukkit" -> "server";
            case "bungeecord", "velocity" -> "proxy";
            case "fabric", "forge", "neoforge" -> "mod";
            default -> "other";
        };
    }

    private static long number(JsonNode node) {
        if (!node.isNumber()) throw new IllegalArgumentException("not a number");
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
        String chart;
        String label;
        String sublabel;
        long value;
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
