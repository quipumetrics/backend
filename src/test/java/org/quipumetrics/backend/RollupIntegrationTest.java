package org.quipumetrics.backend;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "QUIPU_TEST_DB_URL", matches = ".+")
class RollupIntegrationTest {

    private static final String[] TABLES = {"users", "services", "service_charts", "submissions", "rollup_platforms",
            "rollup_charts", "rollup_state", "bstats_links"};
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 3, 20, 12, 10);
    private static final LocalDate TODAY = NOW.toLocalDate();
    private static final LocalDateTime WINDOW = TODAY.atTime(11, 0);
    private static final String HOST = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_HOST = "22222222-2222-4222-8222-222222222222";

    private final DriverManagerDataSource dataSource = new DriverManagerDataSource(System.getenv("QUIPU_TEST_DB_URL"),
            System.getenv("QUIPU_TEST_DB_USER"), System.getenv("QUIPU_TEST_DB_PASSWORD"));
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private boolean created;

    @BeforeEach
    void createTables() {
        // Never touch tables this test did not create.
        assertEquals(0, count("information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('"
                + String.join("','", TABLES) + "')"), "the test database already has Quipu tables");
        created = true;
        schema();
        jdbc.update("INSERT INTO services (id, owner_id, name, visibility) "
                + "VALUES (1, 1, 'one', 'public'), (4210, 1, 'two', 'private')");
        register(4210, "configured_worlds", "single_line");
        register(4210, "language_used", "simple_pie");
        register(4210, "enabled_modules", "advanced_pie");
        register(4210, "storage_backend", "drilldown_pie");
        register(4210, "players_per_hour", "advanced_bar");
        register(1, "many", "advanced_pie");
        register(1, "same", "advanced_pie");
    }

    @AfterEach
    void dropTables() {
        if (created) jdbc.execute("DROP TABLE IF EXISTS " + String.join(", ", TABLES));
    }

    @Test
    void rollsUpAWindowOnce() throws IOException {
        partitions(NOW).create();
        String all = new String(getClass().getResourceAsStream("/examples/bukkit-all-chart-types.json")
                .readAllBytes());
        insert("bukkit", 4210, HOST, WINDOW, all);
        insert("bukkit", 4210, HOST, WINDOW.plusMinutes(29), all);
        insert("velocity", 4210, HOST, WINDOW, all);
        insert("bukkit", 4210, OTHER_HOST, WINDOW, all);
        insert("bukkit", 4210, OTHER_HOST, WINDOW, "{}");
        insert("bukkit", 7, HOST, WINDOW.minusDays(1), all);

        rollup(NOW).run();
        int platforms = count("rollup_platforms");
        int charts = count("rollup_charts");
        rollup(NOW).run();

        assertEquals(platforms, count("rollup_platforms"));
        assertEquals(charts, count("rollup_charts"));
        assertEquals(TODAY.atTime(12, 0), Rollup.doneUntil(jdbc));
        assertEquals(0, count("rollup_platforms WHERE service_id = 7"));
        assertEquals(0, count("rollup_charts WHERE chart_id IN ('permission_plugin', 'active_sessions')"));
        assertEquals(List.of("=2/4/548", "$proxy=1/1/137", "$server=2/3/411", "bukkit=2/3/411", "velocity=1/1/137"),
                jdbc.queryForList(
                "SELECT CONCAT(platform, '=', hosts, '/', submissions, '/', players) FROM rollup_platforms "
                        + "WHERE service_id = 4210 ORDER BY platform", String.class));
        assertEquals(2, value("$platform", "server", "bukkit"));
        assertEquals(1, value("$platform", "proxy", "velocity"));
        assertEquals(16, value("configured_worlds", "", ""));
        assertEquals(4, value("language_used", "es", ""));
        assertEquals(3248, value("enabled_modules", "rewards", ""));
        assertEquals(1360, value("storage_backend", "sql", "mariadb"));
        assertEquals(16, value("players_per_hour", "weekday", "0"));
    }

    @Test
    void waitsForTheWindowAndItsGracePeriod() {
        partitions(NOW).create();
        insert("fabric", 1, HOST, TODAY.atTime(11, 45), AggregationTest.payload(1, "1.21.4", null, ""));

        rollup(TODAY.atTime(12, 1)).run();
        assertEquals(0, count("rollup_platforms"));
        rollup(TODAY.atTime(12, 2)).run();
        assertEquals(3, count("rollup_platforms"));
    }

    @Test
    void rollsBackAFailedWindowAndRetriesIt() {
        partitions(NOW).create();
        insert("fabric", 1, HOST, WINDOW, AggregationTest.payload(1, "1.21.4", null, ""));
        jdbc.execute("DROP TABLE rollup_charts");

        assertThrows(RuntimeException.class, () -> rollup(NOW).run());
        assertEquals(0, count("rollup_platforms"));
        assertEquals(0, count("rollup_state"));

        schema();
        rollup(NOW).run();
        assertEquals(3, count("rollup_platforms"));
    }

    @Test
    void foldsLabelsAndKeepsLookalikesApart() {
        partitions(NOW).create();
        for (int row = 0; row < 5; row++) {
            int first = row * 64;
            String values = IntStream.range(first, first + 64).mapToObj(i -> "\"k" + i + "\":" + (i + 10))
                    .collect(Collectors.joining(","));
            insert("fabric", 1, HOST, WINDOW, AggregationTest.payload(1, "1.21.4", null,
                    "{\"chartId\":\"many\",\"data\":{\"values\":{" + values + "}}}"));
        }
        insert("fabric", 1, HOST, WINDOW, AggregationTest.payload(1, "1.21.4", null, """
                {"chartId":"same","data":{"values":{"a":1,"A":1,"a ":1,"\\u00e1":1}}}"""));

        rollup(NOW).run();

        assertEquals(Aggregation.MAX_LABELS, count("rollup_charts WHERE chart_id = 'many'"));
        assertEquals(IntStream.range(10, 330).sum(), jdbc.queryForObject(
                "SELECT SUM(value) FROM rollup_charts WHERE chart_id = 'many'", Integer.class));
        assertEquals(4, count("rollup_charts WHERE chart_id = 'same'"));
    }

    @Test
    void createsPartitionsAheadAndDropsOnlyRolledUpDays() {
        LocalDateTime past = NOW.minusDays(10);
        partitions(past).create();
        assertEquals(names(past.toLocalDate(), 4), partitionNames());
        String payload = AggregationTest.payload(1, "1.21.4", null, "");
        insert("fabric", 1, HOST, past, payload);
        insert("fabric", 1, HOST, past.plusDays(1), payload);
        rollup(past.toLocalDate().plusDays(1).atTime(0, 5)).run();

        // Beyond the last day partition, so it sits in the catch-all until that is split.
        insert("fabric", 1, HOST, NOW.plusDays(2), payload);
        partitions(NOW).maintain();

        LocalDate kept = past.toLocalDate().plusDays(1);
        assertEquals(names(kept, 13), partitionNames());
        assertEquals(1, count("submissions PARTITION (p" + compact(TODAY.plusDays(2)) + ")"));
        assertEquals(2, count("submissions"));

        rollup(NOW).run();
        partitions(NOW).expire();
        // Days that ended more than 7 days ago are gone.
        assertEquals(names(TODAY.minusDays(7), 11), partitionNames());
        assertEquals(1, count("submissions"));

        insert("fabric", 1, HOST, NOW.plusYears(1), payload);
    }

    @Test
    void startsWithPartitionsInPlace() {
        try (var context = SpringApplication.run(QuipuBackend.class, "--server.port=0",
                "--spring.datasource.url=" + dataSource.getUrl(),
                "--spring.datasource.username=" + dataSource.getUsername(),
                "--spring.datasource.password=" + dataSource.getPassword())) {
            assertTrue(partitionNames().contains("p" + compact(LocalDate.now(ZoneOffset.UTC).plusDays(3))));
        }
    }

    private void schema() {
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
    }

    private void register(long service, String chart, String type) {
        jdbc.update("INSERT INTO service_charts (service_id, chart_id, position, title, type, visible) "
                + "VALUES (?, ?, 0, ?, ?, FALSE)", service, chart, chart, type);
    }

    private Partitions partitions(LocalDateTime now) {
        return new Partitions(jdbc, Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    private Rollup rollup(LocalDateTime now) {
        return new Rollup(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    private void insert(String platform, long service, String host, LocalDateTime at, String payload) {
        jdbc.update("INSERT INTO submissions (received_at, platform, service_id, server_uuid, payload) "
                + "VALUES (?, ?, ?, ?, ?)", at, platform, service, host, payload);
    }

    private int count(String from) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private long value(String chart, String label, String sublabel) {
        return jdbc.queryForObject("SELECT SUM(value) FROM rollup_charts WHERE service_id = 4210 AND chart_id = ? "
                + "AND label = ? AND sublabel = ?", Long.class, chart, label, sublabel);
    }

    private List<String> partitionNames() {
        return jdbc.queryForList("SELECT PARTITION_NAME FROM information_schema.PARTITIONS WHERE TABLE_SCHEMA = "
                + "DATABASE() AND TABLE_NAME = 'submissions' ORDER BY PARTITION_ORDINAL_POSITION", String.class);
    }

    private List<String> names(LocalDate first, int days) {
        List<String> names = new ArrayList<>(first.datesUntil(first.plusDays(days))
                .map(day -> "p" + compact(day)).toList());
        names.add("pmax");
        return names;
    }

    private String compact(LocalDate day) {
        return day.format(DateTimeFormatter.BASIC_ISO_DATE);
    }
}
