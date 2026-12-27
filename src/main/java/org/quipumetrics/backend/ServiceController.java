package org.quipumetrics.backend;

import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The public read API. */
@CrossOrigin
@RestController
@RequiredArgsConstructor
class ServiceController {

    private static final int PAGE_SIZE = 50;
    private static final BigDecimal MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    // Epoch based, so buckets are UTC aligned whatever the session time zone is.
    private static final String BUCKET = "TIMESTAMPDIFF(SECOND, '1970-01-01', window_start) DIV ?";

    private final JdbcTemplate jdbc;
    private final PanelAuth auth;

    /** Start of the last closed window. */
    static LocalDateTime window(JdbcTemplate jdbc) {
        return Rollup.doneUntil(jdbc).minusMinutes(Rollup.WINDOW_MINUTES);
    }

    static String iso(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC).toString();
    }

    @GetMapping("/v1/services")
    ResponseEntity<Page> list(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page, HttpServletRequest request) {
        Long user = auth.user(request);
        if (page < 0) throw bad("page must not be negative");
        String like = "%" + q.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        String where = " WHERE s.visibility = 'public' AND s.name LIKE ? ESCAPE '!'";
        List<Item> services = jdbc.query("SELECT s.id, s.name, u.login, COALESCE(p.hosts, 0) AS now_hosts, "
                        + "COALESCE(p.players, 0) FROM services s LEFT JOIN users u ON u.id = s.owner_id "
                        + "LEFT JOIN rollup_platforms p ON p.service_id = s.id AND p.window_start = ? "
                        + "AND p.platform = ''" + where + " ORDER BY now_hosts DESC, s.created_at, s.name, s.id "
                        + "LIMIT ? OFFSET ?",
                (row, i) -> new Item(row.getLong(1), row.getString(2), row.getString(3), row.getLong(4),
                        row.getLong(5)),
                window(jdbc), like, PAGE_SIZE, (long) page * PAGE_SIZE);
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM services s" + where, Long.class, like);
        return reply(user, new Page(services, total));
    }

    @GetMapping("/v1/services/{id}")
    ResponseEntity<Detail> detail(@PathVariable long id, HttpServletRequest request) {
        Long user = auth.user(request);
        Service service = find(id, user);
        LocalDateTime window = window(jdbc);
        List<Figures> rows = jdbc.query("SELECT platform, hosts, submissions, players FROM rollup_platforms "
                        + "WHERE service_id = ? AND window_start = ? ORDER BY platform",
                (row, i) -> new Figures(row.getString(1), row.getLong(2), row.getLong(3), row.getLong(4)),
                id, window);
        Figures total = rows.stream().filter(r -> r.getPlatform().isEmpty()).findFirst()
                .orElse(new Figures("", 0, 0, 0));
        return reply(user, new Detail(id, service.getName(), service.getOwner(), service.getVisibility(),
                iso(service.getCreatedAt()), iso(window),
                rows.stream().filter(r -> Platforms.isKey(r.getPlatform())).toList(), total.getHosts(),
                total.getPlayers(), peak(id, "hosts"), peak(id, "players"), charts(id, service.isOwned()),
                jdbc.queryForList("SELECT bstats_id FROM bstats_links WHERE service_id = ? "
                        + "AND approved_at IS NOT NULL ORDER BY bstats_id", Integer.class, id)));
    }

    @GetMapping("/v1/services/{id}/history")
    ResponseEntity<List<Point>> history(@PathVariable long id, @RequestParam(defaultValue = "30d") String range,
                                        @RequestParam(required = false) String platform,
                                        @RequestParam(required = false) String family, HttpServletRequest request) {
        Long user = auth.user(request);
        find(id, user);
        Scope scope = scope(platform, family);
        Buckets buckets = buckets(range);
        return reply(user, jdbc.query("SELECT " + BUCKET + " AS bucket, ROUND(AVG(hosts)), ROUND(AVG(players)) "
                        + "FROM rollup_platforms WHERE service_id = ? AND platform = ? AND window_start >= ? "
                        + "AND window_start < ? GROUP BY bucket ORDER BY bucket",
                (row, i) -> new Point(buckets.at(row.getLong(1)), row.getLong(2), row.getLong(3)),
                buckets.getSeconds(), id, scope.getRow(), buckets.getFrom(), buckets.getTo()));
    }

    @GetMapping("/v1/services/{id}/charts")
    ResponseEntity<Map<String, List<Value>>> values(@PathVariable long id,
                                                    @RequestParam(required = false) String platform,
                                                    @RequestParam(required = false) String family,
                                                    HttpServletRequest request) {
        Long user = auth.user(request);
        Service service = find(id, user);
        Scope scope = scope(platform, family);
        Map<String, List<Value>> values = new LinkedHashMap<>();
        Aggregation.BUILT_IN.forEach(chart -> values.put(chart, new ArrayList<>()));
        charts(id, service.isOwned()).forEach(chart -> values.put(chart.getId(), new ArrayList<>()));

        List<Object> args = new ArrayList<>();
        args.add(id);
        args.addAll(values.keySet());
        args.add(window(jdbc));
        args.addAll(scope.getKeys());
        jdbc.query("SELECT chart_id, label, sublabel, SUM(value) AS total FROM rollup_charts "
                        + "WHERE service_id = ? AND chart_id IN (" + marks(values.size()) + ") AND window_start = ?"
                        + scope.filter() + " GROUP BY chart_id, label, sublabel ORDER BY total DESC, label, sublabel",
                row -> {
                    values.get(row.getString(1))
                            .add(new Value(row.getString(2), row.getString(3), clamp(row.getBigDecimal(4))));
                }, args.toArray());
        return reply(user, values);
    }

    @GetMapping("/v1/services/{id}/charts/{chartId}/history")
    ResponseEntity<List<ValuePoint>> valueHistory(@PathVariable long id, @PathVariable String chartId,
                                                  @RequestParam(defaultValue = "30d") String range,
                                                  @RequestParam(required = false) String platform,
                                                  @RequestParam(required = false) String family,
                                                  HttpServletRequest request) {
        Long user = auth.user(request);
        Service service = find(id, user);
        if (!Aggregation.BUILT_IN.contains(chartId)
                && charts(id, service.isOwned()).stream().noneMatch(c -> c.getId().equals(chartId)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "chart not found");
        Scope scope = scope(platform, family);
        Buckets buckets = buckets(range);

        Map<Long, BigDecimal> windows = new HashMap<>();
        jdbc.query("SELECT " + BUCKET + " AS bucket, COUNT(*) FROM rollup_platforms WHERE service_id = ? "
                        + "AND platform = ? AND window_start >= ? AND window_start < ? GROUP BY bucket",
                row -> {
                    windows.put(row.getLong(1), row.getBigDecimal(2));
                }, buckets.getSeconds(), id, scope.getRow(), buckets.getFrom(), buckets.getTo());

        List<Object> args = new ArrayList<>(List.of(buckets.getSeconds(), id, chartId, buckets.getFrom(),
                buckets.getTo()));
        args.addAll(scope.getKeys());
        return reply(user, jdbc.query("SELECT " + BUCKET + " AS bucket, label, sublabel, SUM(value) AS total "
                        + "FROM rollup_charts WHERE service_id = ? AND chart_id = ? AND window_start >= ? "
                        + "AND window_start < ?" + scope.filter()
                        + " GROUP BY bucket, label, sublabel ORDER BY bucket, total DESC, label, sublabel",
                (row, i) -> new ValuePoint(buckets.at(row.getLong(1)), row.getString(2), row.getString(3),
                        clamp(row.getBigDecimal(4).divide(windows.get(row.getLong(1)), 0, RoundingMode.HALF_UP))),
                args.toArray()));
    }

    /** A missing service and someone else's private one look the same. */
    private Service find(long id, Long user) {
        return jdbc.query("SELECT s.name, u.login, s.visibility, s.created_at, s.owner_id FROM services s "
                                + "LEFT JOIN users u ON u.id = s.owner_id WHERE s.id = ?",
                        (row, i) -> new Service(row.getString(1), row.getString(2), row.getString(3),
                                row.getObject(4, LocalDateTime.class), user != null && row.getLong(5) == user), id)
                .stream().filter(s -> s.isOwned() || !s.getVisibility().equals("private")).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "service not found"));
    }

    private List<Chart> charts(long id, boolean owned) {
        return jdbc.query("SELECT chart_id, title, type, visible FROM service_charts "
                        + "WHERE service_id = ? AND (visible OR ?) ORDER BY position",
                (row, i) -> new Chart(row.getString(1), row.getString(2), row.getString(3), row.getBoolean(4)),
                id, owned);
    }

    // column is one of two constants, never input.
    private Peak peak(long id, String column) {
        return jdbc.query("SELECT " + column + ", window_start FROM rollup_platforms WHERE service_id = ? "
                        + "AND platform = '' ORDER BY " + column + " DESC, window_start LIMIT 1",
                (row, i) -> new Peak(row.getLong(1), iso(row.getObject(2, LocalDateTime.class))), id)
                .stream().findFirst().orElse(null);
    }

    private Buckets buckets(String range) {
        LocalDateTime end = Rollup.doneUntil(jdbc);
        return switch (range) {
            case "24h" -> new Buckets(1_800, end.minusHours(24), end);
            case "7d" -> new Buckets(3_600, end.minusDays(7), end);
            case "30d" -> new Buckets(86_400, end.minusDays(30), end);
            case "1y" -> new Buckets(86_400, end.minusYears(1), end);
            default -> throw bad("range must be 24h, 7d, 30d or 1y");
        };
    }

    private static Scope scope(String platform, String family) {
        if (platform != null && family != null) throw bad("platform and family are mutually exclusive");
        if (platform != null) {
            if (!Platforms.isKey(platform)) throw bad("unknown platform");
            return new Scope(platform, List.of(platform));
        }
        if (family == null) return new Scope("", List.of());
        List<String> members = Platforms.members(family);
        if (members.isEmpty()) throw bad("unknown family");
        return new Scope("$" + family, members);
    }

    private static String marks(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static long clamp(BigDecimal value) {
        return value.max(MIN).min(MAX).longValue();
    }

    private static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static <T> ResponseEntity<T> reply(Long user, T body) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, user == null ? "public, max-age=300" : "private, no-store")
                .body(body);
    }

    @Getter
    @AllArgsConstructor
    private static class Service {
        private final String name;
        private final String owner;
        private final String visibility;
        private final LocalDateTime createdAt;
        private final boolean owned;
    }

    /** The rollup_platforms row and the platform keys a filter stands for, no keys meaning all. */
    @Getter
    @AllArgsConstructor
    private static class Scope {
        private final String row;
        private final List<String> keys;

        String filter() {
            return keys.isEmpty() ? "" : " AND platform IN (" + marks(keys.size()) + ")";
        }
    }

    @Getter
    @AllArgsConstructor
    private static class Buckets {
        private final long seconds;
        private final LocalDateTime from;
        private final LocalDateTime to;

        String at(long bucket) {
            return Instant.ofEpochSecond(bucket * seconds).toString();
        }
    }

    @Getter
    @AllArgsConstructor
    static class Page {
        private final List<Item> services;
        private final long total;
    }

    @Getter
    @AllArgsConstructor
    static class Item {
        private final long id;
        private final String name;
        private final String owner;
        private final long hosts;
        private final long players;
    }

    @Getter
    @AllArgsConstructor
    static class Detail {
        private final long id;
        private final String name;
        private final String owner;
        private final String visibility;
        private final String createdAt;
        private final String window;
        private final List<Figures> platforms;
        private final long hosts;
        private final long players;
        private final Peak recordHosts;
        private final Peak recordPlayers;
        private final List<Chart> charts;
        private final List<Integer> bstats;
    }

    @Getter
    @AllArgsConstructor
    static class Figures {
        private final String platform;
        private final long hosts;
        private final long submissions;
        private final long players;
    }

    @Getter
    @AllArgsConstructor
    static class Peak {
        private final long value;
        private final String at;
    }

    @Getter
    @AllArgsConstructor
    static class Chart {
        private final String id;
        private final String title;
        private final String type;
        private final boolean visible;
    }

    @Getter
    @AllArgsConstructor
    static class Point {
        private final String at;
        private final long hosts;
        private final long players;
    }

    @Getter
    @AllArgsConstructor
    static class Value {
        private final String label;
        private final String sublabel;
        private final long value;
    }

    @Getter
    @AllArgsConstructor
    static class ValuePoint {
        private final String at;
        private final String label;
        private final String sublabel;
        private final long value;
    }
}
