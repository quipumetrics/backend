package org.quipumetrics.backend;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** The daily partitions of submissions, named pYYYYMMDD, and their retention. */
@Slf4j
@Component
@RequiredArgsConstructor
class Partitions {

    private static final int DAYS_AHEAD = 3;
    private static final int KEEP_DAYS = 7;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    // Also runs before the web server starts. WAIT keeps a blocked ALTER from queueing inserts for long.
    @PostConstruct
    void create() {
        LocalDate today = now().toLocalDate();
        LocalDate last = today.plusDays(DAYS_AHEAD);
        List<LocalDate> days = days();
        LocalDate next = days.isEmpty() ? oldest(today) : days.getLast().plusDays(1);
        if (next.isAfter(last)) return;
        String partitions = next.datesUntil(last.plusDays(1))
                .map(day -> "PARTITION " + name(day) + " VALUES LESS THAN ('" + day.plusDays(1) + "')")
                .collect(Collectors.joining(", "));
        jdbc.execute("ALTER TABLE submissions WAIT 5 REORGANIZE PARTITION pmax INTO (" + partitions
                + ", PARTITION pmax VALUES LESS THAN (MAXVALUE))");
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void maintain() {
        create();
        expire();
    }

    void expire() {
        LocalDateTime cutoff = now().minusDays(KEEP_DAYS);
        LocalDateTime done = Rollup.doneUntil(jdbc);
        for (LocalDate day : days()) {
            LocalDateTime end = day.plusDays(1).atStartOfDay();
            if (end.isAfter(cutoff)) return;
            if (end.isAfter(done)) {
                log.warn("Keeping raw submissions from {} on: rollups only reach {}", day, done);
                return;
            }
            jdbc.execute("ALTER TABLE submissions WAIT 5 DROP PARTITION " + name(day));
        }
    }

    private List<LocalDate> days() {
        return jdbc.queryForList("SELECT PARTITION_NAME FROM information_schema.PARTITIONS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'submissions' "
                        + "AND PARTITION_NAME <> 'pmax' ORDER BY PARTITION_NAME", String.class)
                .stream().map(name -> LocalDate.parse(name.substring(1), DateTimeFormatter.BASIC_ISO_DATE)).toList();
    }

    // Rows that only reached the catch-all get their own day too.
    private LocalDate oldest(LocalDate today) {
        LocalDateTime first = jdbc.queryForObject("SELECT MIN(received_at) FROM submissions", LocalDateTime.class);
        return first != null && first.toLocalDate().isBefore(today) ? first.toLocalDate() : today;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String name(LocalDate day) {
        return "p" + day.format(DateTimeFormatter.BASIC_ISO_DATE);
    }
}
