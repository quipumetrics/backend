package org.quipumetrics.backend;

import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The owner API, called by the web server only. Someone else's service is always a 404. */
@RestController
@RequestMapping("/v1/panel")
@RequiredArgsConstructor
class PanelController {

    private static final int MAX_SERVICES = 100;
    private static final int MIN_ID = 10_000_000;
    private static final int MAX_ID = 99_999_999;
    private static final int MAX_CHARTS = 64;
    private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9_-]{1,39}");
    private static final Set<String> VISIBILITIES = Set.of("private", "unlisted", "public");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final PanelAuth auth;
    private final SecureRandom random = new SecureRandom();

    @PutMapping("/user")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void user(@RequestBody JsonNode body, HttpServletRequest request) {
        long user = auth.require(request);
        String login = string(body, "login");
        if (!LOGIN.matcher(login).matches()) throw bad("invalid login");
        jdbc.update("INSERT INTO users (id, login) VALUES (?, ?) ON DUPLICATE KEY UPDATE login = VALUES(login)",
                user, login);
    }

    @GetMapping("/services")
    List<Owned> services(HttpServletRequest request) {
        long user = auth.require(request);
        LocalDateTime window = ServiceController.window(jdbc);
        return jdbc.queryForList("SELECT id, name, visibility FROM services WHERE owner_id = ? "
                        + "ORDER BY created_at, name", user)
                .stream().map(row -> owned((Long) row.get("id"), (String) row.get("name"),
                        (String) row.get("visibility"), window))
                .toList();
    }

    @PostMapping("/services")
    @ResponseStatus(HttpStatus.CREATED)
    Created create(@RequestBody JsonNode body, HttpServletRequest request) {
        long user = auth.require(request);
        String name = text(body, "name", 3, 32);
        String visibility = visibility(body);
        // frugale: concurrent creations can overshoot the cap slightly; lock per owner if that matters.
        if (jdbc.queryForObject("SELECT COUNT(*) FROM services WHERE owner_id = ?", Integer.class, user)
                >= MAX_SERVICES) throw conflict("at most " + MAX_SERVICES + " services per owner");
        while (true) {
            long id = random.nextInt(MIN_ID, MAX_ID + 1);
            try {
                jdbc.update("INSERT INTO services (id, owner_id, name, visibility) VALUES (?, ?, ?, ?)",
                        id, user, name, visibility);
                return new Created(id);
            } catch (DuplicateKeyException e) {
                // Either unique key may have failed: a taken name is a conflict, a taken id is drawn again.
                if (!jdbc.queryForList("SELECT id FROM services WHERE owner_id = ? AND name = ?", Long.class,
                        user, name).isEmpty()) throw conflict("you already have a service with this name");
            }
        }
    }

    @PutMapping("/services/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(@PathVariable long id, @RequestBody JsonNode body, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        String name = text(body, "name", 3, 32);
        String visibility = visibility(body);
        try {
            jdbc.update("UPDATE services SET name = ?, visibility = ? WHERE id = ?", name, visibility, id);
        } catch (DuplicateKeyException e) {
            throw conflict("you already have a service with this name");
        }
    }

    @DeleteMapping("/services/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id, HttpServletRequest request) {
        long user = auth.require(request);
        transaction.executeWithoutResult(status -> {
            if (jdbc.update("DELETE FROM services WHERE id = ? AND owner_id = ?", id, user) == 0) throw missing();
            jdbc.update("DELETE FROM service_charts WHERE service_id = ?", id);
            jdbc.update("DELETE FROM rollup_platforms WHERE service_id = ?", id);
            jdbc.update("DELETE FROM rollup_charts WHERE service_id = ?", id);
        });
    }

    @PutMapping("/services/{id}/charts")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void charts(@PathVariable long id, @RequestBody JsonNode body, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        if (!body.isArray() || body.size() > MAX_CHARTS)
            throw bad("expected an array of at most " + MAX_CHARTS + " charts");
        Set<String> ids = new HashSet<>();
        List<Object[]> rows = new ArrayList<>();
        for (JsonNode chart : body) {
            String chartId = string(chart, "id");
            if (!Aggregation.CHART_ID.matcher(chartId).matches()) throw bad("invalid chart id");
            if (!ids.add(chartId)) throw bad("duplicate chart id " + chartId);
            String title = text(chart, "title", 1, 48);
            String type = string(chart, "type");
            if (!Aggregation.CHART_TYPES.contains(type)) throw bad("unknown chart type");
            JsonNode visible = chart.path("visible");
            if (!visible.isBoolean()) throw bad("visible must be a boolean");
            rows.add(new Object[]{id, chartId, rows.size(), title, type, visible.asBoolean()});
        }
        transaction.executeWithoutResult(status -> {
            // Serializes concurrent replacements of one service.
            if (jdbc.queryForList("SELECT id FROM services WHERE id = ? FOR UPDATE", Long.class, id).isEmpty())
                throw missing();
            jdbc.update("DELETE FROM service_charts WHERE service_id = ?", id);
            jdbc.batchUpdate("INSERT INTO service_charts (service_id, chart_id, position, title, type, visible) "
                    + "VALUES (?, ?, ?, ?, ?, ?)", rows);
        });
    }

    @GetMapping("/services/{id}/submissions")
    List<Submission> submissions(@PathVariable long id, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        return jdbc.query("SELECT received_at, platform, country, payload FROM submissions WHERE service_id = ? "
                + "ORDER BY received_at DESC, id DESC LIMIT 10", (row, i) -> {
            String platform = row.getString(2);
            JsonNode payload = JSON.readTree(row.getString(4));
            String version = payload.required("platformVersion").asString();
            String software = ImplementationParser.parse(platform, version,
                    payload.path("platformName").asString(null));
            return new Submission(ServiceController.iso(row.getObject(1, LocalDateTime.class)), platform,
                    software, ImplementationParser.minecraft(platform, version),
                    payload.required("service").required("version").asString(), row.getString(3),
                    payload.required("playerAmount").asLong());
        }, id);
    }

    private Owned owned(long id, String name, String visibility, LocalDateTime window) {
        long hosts = 0;
        long players = 0;
        List<String> platforms = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT platform, hosts, players FROM rollup_platforms "
                + "WHERE service_id = ? AND window_start = ? ORDER BY platform", id, window)) {
            String platform = (String) row.get("platform");
            if (platform.isEmpty()) {
                hosts = (Long) row.get("hosts");
                players = (Long) row.get("players");
            } else if (Platforms.isKey(platform)) {
                platforms.add(platform);
            }
        }
        LocalDateTime last = jdbc.queryForObject("SELECT MAX(received_at) FROM submissions WHERE service_id = ?",
                LocalDateTime.class, id);
        return new Owned(id, name, visibility, hosts, players, platforms, ServiceController.iso(last));
    }

    private void own(long id, long user) {
        if (jdbc.queryForList("SELECT id FROM services WHERE id = ? AND owner_id = ?", Long.class, id, user)
                .isEmpty()) throw missing();
    }

    private static String visibility(JsonNode body) {
        String visibility = string(body, "visibility");
        if (!VISIBILITIES.contains(visibility)) throw bad("visibility must be private, unlisted or public");
        return visibility;
    }

    private static String string(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isString()) throw bad(field + " must be a string");
        return value.asString();
    }

    private static String text(JsonNode body, String field, int min, int max) {
        String text = string(body, field).strip();
        int length = text.codePointCount(0, text.length());
        if (length < min || length > max || text.codePoints().anyMatch(Character::isISOControl))
            throw bad(field + " must be " + min + " to " + max + " characters without control characters");
        return text;
    }

    private static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "service not found");
    }

    @Getter
    @AllArgsConstructor
    static class Created {
        private final long id;
    }

    @Getter
    @AllArgsConstructor
    static class Owned {
        private final long id;
        private final String name;
        private final String visibility;
        private final long hosts;
        private final long players;
        private final List<String> platforms;
        private final String lastSubmission;
    }

    @Getter
    @AllArgsConstructor
    static class Submission {
        private final String at;
        private final String platform;
        private final String software;
        private final String minecraft;
        private final String version;
        private final String country;
        private final long players;
    }
}
