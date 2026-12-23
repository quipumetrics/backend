package org.quipumetrics.backend;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Turns closed 30 minute UTC windows into rollup rows, oldest first. */
@Slf4j
@Component
@RequiredArgsConstructor
class Rollup {

    static final int WINDOW_MINUTES = 30;
    // Lets inserts stamped just before the window end commit.
    private static final Duration GRACE = Duration.ofMinutes(2);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;

    // A failure is logged by the scheduler and the same window is retried on the next run.
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    void run() {
        LocalDateTime limit = floor(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minus(GRACE));
        LocalDateTime done;
        while ((done = doneUntil(jdbc)).isBefore(limit)) {
            LocalDateTime next = jdbc.queryForObject(
                    "SELECT MIN(received_at) FROM submissions WHERE received_at >= ? AND received_at < ?",
                    LocalDateTime.class, done, limit);
            if (next == null) {
                mark(limit);
                return;
            }
            transaction.executeWithoutResult(status -> roll(floor(next)));
        }
    }

    static LocalDateTime doneUntil(JdbcTemplate jdbc) {
        List<LocalDateTime> done = jdbc.queryForList("SELECT done_until FROM rollup_state WHERE id = 1",
                LocalDateTime.class);
        return done.isEmpty() ? LocalDateTime.of(1000, 1, 1, 0, 0) : done.getFirst();
    }

    private void roll(LocalDateTime start) {
        LocalDateTime end = start.plusMinutes(WINDOW_MINUTES);
        List<Long> services = jdbc.queryForList(
                "SELECT DISTINCT service_id FROM submissions WHERE received_at >= ? AND received_at < ?",
                Long.class, start, end);
        for (long service : services) roll(service, start, end);
        mark(end);
    }

    private void roll(long service, LocalDateTime start, LocalDateTime end) {
        // The lock makes a concurrent delete wait, so it also removes the rows written here.
        if (jdbc.queryForList("SELECT id FROM services WHERE id = ? LOCK IN SHARE MODE", Long.class, service)
                .isEmpty()) return;
        Map<String, String> types = new HashMap<>();
        jdbc.query("SELECT chart_id, type FROM service_charts WHERE service_id = ?", row -> {
            types.put(row.getString(1), row.getString(2));
        }, service);

        Aggregation aggregation = new Aggregation(types);
        jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement("SELECT id, platform, server_uuid, country, "
                    + "payload FROM submissions WHERE service_id = ? AND received_at >= ? AND received_at < ?");
            statement.setFetchSize(500);
            statement.setLong(1, service);
            statement.setObject(2, start);
            statement.setObject(3, end);
            return statement;
        }, row -> {
            long id = row.getLong(1);
            String platform = row.getString(2);
            String serverUuid = row.getString(3);
            String country = row.getString(4);
            String payload = row.getString(5);
            try {
                aggregation.add(platform, serverUuid, country, JSON.readTree(payload));
            } catch (RuntimeException e) {
                log.warn("Skipping malformed submission {}: {}", id, e.getClass().getSimpleName());
            }
        });

        jdbc.batchUpdate("INSERT INTO rollup_platforms (service_id, window_start, platform, hosts, submissions, "
                + "players) VALUES (?, ?, ?, ?, ?, ?)", aggregation.getPlatforms().entrySet().stream()
                .map(e -> new Object[]{service, start, e.getKey(), e.getValue().getHosts(),
                        e.getValue().getSubmissions(), e.getValue().getPlayers()})
                .toList());
        jdbc.batchUpdate("INSERT INTO rollup_charts (service_id, window_start, chart_id, platform, label, sublabel, "
                + "value) VALUES (?, ?, ?, ?, ?, ?, ?)", aggregation.cells().stream()
                .map(c -> new Object[]{service, start, c.getChart(), c.getPlatform(), c.getLabel(), c.getSublabel(),
                        c.getValue()})
                .toList());
    }

    private void mark(LocalDateTime until) {
        jdbc.update("INSERT INTO rollup_state (id, done_until) VALUES (1, ?) "
                + "ON DUPLICATE KEY UPDATE done_until = VALUES(done_until)", until);
    }

    private static LocalDateTime floor(LocalDateTime time) {
        return time.truncatedTo(ChronoUnit.HOURS).plusMinutes(time.getMinute() / WINDOW_MINUTES * WINDOW_MINUTES);
    }
}
