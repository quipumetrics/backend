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
    private static final int MAX_BSTATS_LINKS = 8;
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

    @GetMapping("/user")
    User user(HttpServletRequest request) {
        return new User(auth.isAdmin(auth.require(request)));
    }

    @GetMapping("/services")
    List<Owned> services(HttpServletRequest request) {
        long user = auth.require(request);
        LocalDateTime window = ServiceController.window(jdbc);
        return jdbc.query("SELECT id, name, visibility, deletion_requested_at FROM services WHERE owner_id = ? "
                        + "ORDER BY created_at, name",
                (row, i) -> owned(row.getLong(1), row.getString(2), row.getString(3),
                        row.getObject(4, LocalDateTime.class), window), user);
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

    @PostMapping("/services/{id}/deletion-request")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void requestDeletion(@PathVariable long id, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        jdbc.update("UPDATE services SET deletion_requested_at = COALESCE(deletion_requested_at, UTC_TIMESTAMP()) "
                + "WHERE id = ?", id);
    }

    @DeleteMapping("/services/{id}/deletion-request")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancelDeletion(@PathVariable long id, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        jdbc.update("UPDATE services SET deletion_requested_at = NULL WHERE id = ?", id);
    }

    @GetMapping("/admin/deletion-requests")
    List<DeletionRequest> deletionRequests(HttpServletRequest request) {
        auth.requireAdmin(request);
        return jdbc.query("SELECT s.id, s.name, u.login, COALESCE(p.hosts, 0), s.deletion_requested_at "
                        + "FROM services s LEFT JOIN users u ON u.id = s.owner_id "
                        + "LEFT JOIN rollup_platforms p ON p.service_id = s.id AND p.window_start = ? "
                        + "AND p.platform = '' WHERE s.deletion_requested_at IS NOT NULL "
                        + "ORDER BY s.deletion_requested_at, s.created_at, s.name, s.id",
                (row, i) -> new DeletionRequest(row.getLong(1), row.getString(2), row.getString(3), row.getLong(4),
                        ServiceController.iso(row.getObject(5, LocalDateTime.class))),
                ServiceController.window(jdbc));
    }

    @PostMapping("/admin/deletion-requests/{id}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approveDeletion(@PathVariable long id, HttpServletRequest request) {
        auth.requireAdmin(request);
        transaction.executeWithoutResult(status -> {
            if (jdbc.update("DELETE FROM services WHERE id = ? AND deletion_requested_at IS NOT NULL", id) == 0)
                throw missing();
            jdbc.update("DELETE FROM service_charts WHERE service_id = ?", id);
            jdbc.update("DELETE FROM rollup_platforms WHERE service_id = ?", id);
            jdbc.update("DELETE FROM rollup_charts WHERE service_id = ?", id);
            jdbc.update("DELETE FROM bstats_links WHERE service_id = ?", id);
        });
    }

    @DeleteMapping("/admin/deletion-requests/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rejectDeletion(@PathVariable long id, HttpServletRequest request) {
        auth.requireAdmin(request);
        if (jdbc.update("UPDATE services SET deletion_requested_at = NULL "
                + "WHERE id = ? AND deletion_requested_at IS NOT NULL", id) == 0) throw missing();
    }

    @PutMapping("/services/{id}/bstats/{bstatsId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void linkBstats(@PathVariable long id, @PathVariable int bstatsId, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        if (bstatsId < 1) throw bad("bStats id must be positive");
        transaction.executeWithoutResult(status -> {
            // Serializes concurrent requests of one service, so the cap holds.
            if (jdbc.queryForList("SELECT id FROM services WHERE id = ? FOR UPDATE", Long.class, id).isEmpty())
                throw missing();
            List<Integer> links = jdbc.queryForList("SELECT bstats_id FROM bstats_links WHERE service_id = ?",
                    Integer.class, id);
            if (links.contains(bstatsId)) return;
            if (!jdbc.queryForList("SELECT service_id FROM bstats_links WHERE bstats_id = ? "
                    + "AND approved_at IS NOT NULL", Long.class, bstatsId).isEmpty())
                throw conflict("this bStats id is linked to another service");
            if (links.size() >= MAX_BSTATS_LINKS)
                throw conflict("at most " + MAX_BSTATS_LINKS + " bStats ids per service");
            jdbc.update("INSERT INTO bstats_links (service_id, bstats_id) VALUES (?, ?)", id, bstatsId);
        });
    }

    @DeleteMapping("/services/{id}/bstats/{bstatsId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlinkBstats(@PathVariable long id, @PathVariable int bstatsId, HttpServletRequest request) {
        long user = auth.require(request);
        own(id, user);
        jdbc.update("DELETE FROM bstats_links WHERE service_id = ? AND bstats_id = ?", id, bstatsId);
    }

    @GetMapping("/admin/bstats-links")
    List<PendingLink> pendingLinks(HttpServletRequest request) {
        auth.requireAdmin(request);
        return jdbc.query("SELECT s.id, s.name, u.login, b.bstats_id, b.requested_at FROM bstats_links b "
                        + "JOIN services s ON s.id = b.service_id LEFT JOIN users u ON u.id = s.owner_id "
                        + "WHERE b.approved_at IS NULL ORDER BY b.requested_at, s.id, b.bstats_id",
                (row, i) -> new PendingLink(row.getLong(1), row.getString(2), row.getString(3), row.getInt(4),
                        ServiceController.iso(row.getObject(5, LocalDateTime.class))));
    }

    @PostMapping("/admin/bstats-links/{serviceId}/{bstatsId}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approveLink(@PathVariable long serviceId, @PathVariable int bstatsId, HttpServletRequest request) {
        auth.requireAdmin(request);
        transaction.executeWithoutResult(status -> {
            // Locks every link to this bStats id, so concurrent approvals of it run one at a time.
            boolean taken = jdbc.queryForList("SELECT service_id, approved_at FROM bstats_links "
                            + "WHERE bstats_id = ? FOR UPDATE", bstatsId).stream()
                    .anyMatch(row -> row.get("approved_at") != null && (Long) row.get("service_id") != serviceId);
            if (jdbc.update("UPDATE bstats_links SET approved_at = UTC_TIMESTAMP() "
                    + "WHERE service_id = ? AND bstats_id = ? AND approved_at IS NULL", serviceId, bstatsId) == 0)
                throw missing();
            if (taken) throw conflict("this bStats id is linked to another service");
        });
    }

    @DeleteMapping("/admin/bstats-links/{serviceId}/{bstatsId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rejectLink(@PathVariable long serviceId, @PathVariable int bstatsId, HttpServletRequest request) {
        auth.requireAdmin(request);
        if (jdbc.update("DELETE FROM bstats_links WHERE service_id = ? AND bstats_id = ? AND approved_at IS NULL",
                serviceId, bstatsId) == 0) throw missing();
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

    private Owned owned(long id, String name, String visibility, LocalDateTime deletionRequestedAt,
                        LocalDateTime window) {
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
        List<Link> bstats = jdbc.query("SELECT bstats_id, approved_at IS NOT NULL FROM bstats_links "
                        + "WHERE service_id = ? ORDER BY bstats_id",
                (row, i) -> new Link(row.getInt(1), row.getBoolean(2)), id);
        return new Owned(id, name, visibility, hosts, players, platforms, ServiceController.iso(last),
                ServiceController.iso(deletionRequestedAt), bstats);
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
        private final String deletionRequestedAt;
        private final List<Link> bstats;
    }

    @Getter
    @AllArgsConstructor
    static class Link {
        private final int id;
        private final boolean approved;
    }

    @Getter
    @AllArgsConstructor
    static class PendingLink {
        private final long serviceId;
        private final String name;
        private final String owner;
        private final int bstatsId;
        private final String requestedAt;
    }

    @Getter
    @AllArgsConstructor
    static class User {
        private final boolean admin;
    }

    @Getter
    @AllArgsConstructor
    static class DeletionRequest {
        private final long id;
        private final String name;
        private final String owner;
        private final long hosts;
        private final String requestedAt;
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
