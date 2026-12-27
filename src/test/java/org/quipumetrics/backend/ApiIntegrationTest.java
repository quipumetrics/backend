package org.quipumetrics.backend;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "QUIPU_TEST_DB_URL", matches = ".+")
class ApiIntegrationTest {

    private static final String[] TABLES = {"users", "services", "service_charts", "submissions", "rollup_platforms",
            "rollup_charts", "rollup_state", "bstats_links"};
    private static final String TOKEN = "test-panel-token";
    // The app runs on this fixed clock, so rollup_state settles at 12:00 and the current window is 11:30.
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 3, 20, 12, 10);
    private static final LocalDateTime DONE = NOW.toLocalDate().atTime(12, 0);
    private static final LocalDateTime WINDOW = DONE.minusMinutes(30);
    private static final LocalDateTime EARLIER = DONE.minusMinutes(60);
    private static final long OWNER = 1;
    private static final long STRANGER = 2;
    private static final long ADMIN = 3;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    // Plain HTTP/1.1: the default client attempts an h2c upgrade, which can stall request bodies.
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private final DriverManagerDataSource dataSource = new DriverManagerDataSource(System.getenv("QUIPU_TEST_DB_URL"),
            System.getenv("QUIPU_TEST_DB_USER"), System.getenv("QUIPU_TEST_DB_PASSWORD"));
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private ConfigurableApplicationContext context;
    private String base;
    private boolean created;

    @BeforeEach
    void guardTables() {
        // Never touch tables this test did not create.
        assertEquals(0, count("information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('"
                + String.join("','", TABLES) + "')"), "the test database already has Quipu tables");
        created = true;
    }

    @AfterEach
    void stop() {
        if (context != null) context.close();
        if (created) jdbc.execute("DROP TABLE IF EXISTS " + String.join(", ", TABLES));
    }

    @Test
    void managesServicesAndTakesSubmissions() throws Exception {
        start(TOKEN);
        assertEquals(204, panel(OWNER, "PUT", "/user", "{\"login\":\"octo_cat\"}").statusCode());
        assertEquals(204, panel(OWNER, "PUT", "/user", "{\"login\":\"Octo-cat\"}").statusCode());
        long id = create(OWNER, "  Alpha  ", "public");
        assertEquals(409, panel(OWNER, "POST", "/services", service("Alpha", "private")).statusCode());
        create(STRANGER, "Alpha", "public");
        long beta = create(OWNER, "Beta", "private");
        assertEquals(409, panel(OWNER, "PUT", "/services/" + beta, service("Alpha", "private")).statusCode());
        assertEquals(204, panel(OWNER, "PUT", "/services/" + beta, service("Beta", "unlisted")).statusCode());

        for (String body : new String[]{"", "{", "null", "[]", "{}", "{\"name\":null,\"visibility\":\"public\"}",
                "{\"name\":5,\"visibility\":\"public\"}", "{\"name\":\"Gamma\"}", service("ab", "public"),
                service("x".repeat(33), "public"), service("a\\u0007b", "public"), service("Gamma", "secret")}) {
            assertEquals(400, panel(OWNER, "POST", "/services", body).statusCode(), body);
            assertEquals(400, panel(OWNER, "PUT", "/services/" + id, body).statusCode(), body);
        }
        for (String body : new String[]{"{}", "{\"login\":1}", "{\"login\":\"a b\"}",
                "{\"login\":\"" + "a".repeat(40) + "\"}"})
            assertEquals(400, panel(OWNER, "PUT", "/user", body).statusCode(), body);
        assertTrue(json(panel(OWNER, "POST", "/services", service("ab", "public"))).get("detail").asString()
                .contains("name"));

        String charts = "[" + chart("language_used", "simple_pie", true) + ","
                + chart("configured_worlds", "single_line", false) + "]";
        assertEquals(204, panel(OWNER, "PUT", "/services/" + id + "/charts", charts).statusCode());
        String tooMany = IntStream.range(0, 65).mapToObj(i -> chart("c" + i, "single_line", true))
                .collect(Collectors.joining(",", "[", "]"));
        for (String body : new String[]{"{}", "[1]", tooMany,
                "[" + chart("a", "single_line", true) + "," + chart("a", "single_line", true) + "]",
                "[" + chart("A", "single_line", true) + "]", "[" + chart("a", "pie", true) + "]",
                "[{\"id\":\"a\",\"title\":\" \",\"type\":\"single_line\",\"visible\":true}]",
                "[{\"id\":\"a\",\"title\":\"t\",\"type\":\"single_line\",\"visible\":\"yes\"}]"})
            assertEquals(400, panel(OWNER, "PUT", "/services/" + id + "/charts", body).statusCode(), body);
        assertEquals(2, count("service_charts WHERE service_id = " + id));

        assertEquals(202, submit(id).statusCode());
        HttpResponse<String> unknown = submit(999_999);
        assertEquals(400, unknown.statusCode());
        assertEquals("unknown service", unknown.body());
        assertEquals(1, count("submissions"));

        HttpResponse<String> submissions = panel(OWNER, "GET", "/services/" + id + "/submissions", null);
        JsonNode latest = json(submissions).get(0);
        assertEquals("bukkit", latest.get("platform").asString());
        assertEquals("Purpur", latest.get("software").asString());
        assertEquals("1.21.4", latest.get("minecraft").asString());
        assertEquals("3.7.2", latest.get("version").asString());
        assertEquals(137, latest.get("players").asInt());
        assertFalse(submissions.body().contains("8a7b6c5d"));

        JsonNode own = json(panel(OWNER, "GET", "/services", null));
        assertEquals(2, own.size());
        assertEquals("Alpha", own.get(0).get("name").asString());
        assertFalse(own.get(0).get("lastSubmission").isNull());
        assertTrue(own.get(1).get("lastSubmission").isNull());

        assertEquals(404, panel(STRANGER, "PUT", "/services/" + id, service("Mine", "public")).statusCode());
        assertEquals(404, panel(STRANGER, "POST", "/services/" + id + "/deletion-request", null).statusCode());
        assertEquals(404, panel(STRANGER, "DELETE", "/services/" + id + "/deletion-request", null).statusCode());
        assertEquals(404, panel(STRANGER, "PUT", "/services/" + id + "/charts", "[]").statusCode());
        assertEquals(404, panel(STRANGER, "GET", "/services/" + id + "/submissions", null).statusCode());

    }

    @Test
    void deletesOnlyWhenAnAdministratorApprovesARequest() throws Exception {
        start(TOKEN);
        assertEquals(204, panel(OWNER, "PUT", "/user", "{\"login\":\"octo_cat\"}").statusCode());
        long id = create(OWNER, "Alpha", "public");
        long other = create(OWNER, "Beta", "public");
        assertTrue(id >= 10_000_000 && id <= 99_999_999, String.valueOf(id));
        assertTrue(other >= 10_000_000 && other <= 99_999_999, String.valueOf(other));
        assertEquals(204, panel(OWNER, "PUT", "/services/" + id + "/charts",
                "[" + chart("language_used", "simple_pie", true) + "]").statusCode());
        row(id, WINDOW, "", 6, 3);
        value(id, WINDOW, "$os", "bukkit", "Linux", 1);
        assertFalse(json(as(OWNER, "/v1/panel/user")).get("admin").asBoolean());
        assertTrue(json(as(ADMIN, "/v1/panel/user")).get("admin").asBoolean());

        String request = "/services/" + id + "/deletion-request";
        String pending = "/admin/deletion-requests/" + id;
        assertEquals(404, panel(ADMIN, "POST", pending + "/approve", null).statusCode());
        assertEquals(404, panel(ADMIN, "DELETE", pending, null).statusCode());
        assertEquals(404, panel(STRANGER, "POST", request, null).statusCode());
        assertEquals(404, panel(ADMIN, "POST", request, null).statusCode());
        assertTrue(json(panel(OWNER, "GET", "/services", null)).get(0).get("deletionRequestedAt").isNull());

        assertEquals(204, panel(OWNER, "POST", request, null).statusCode());
        jdbc.update("UPDATE services SET deletion_requested_at = '2026-03-01 08:00:00' WHERE id = ?", id);
        assertEquals(204, panel(OWNER, "POST", request, null).statusCode());
        assertEquals("2026-03-01T08:00:00Z", json(panel(OWNER, "GET", "/services", null)).get(0)
                .get("deletionRequestedAt").asString());
        assertEquals(404, panel(STRANGER, "DELETE", request, null).statusCode());
        assertEquals(202, submit(id).statusCode());
        assertEquals(200, get("/v1/services/" + id).statusCode());

        assertEquals(204, panel(OWNER, "POST", "/services/" + other + "/deletion-request", null).statusCode());
        JsonNode requests = json(panel(ADMIN, "GET", "/admin/deletion-requests", null));
        assertEquals(2, requests.size());
        assertEquals(id, requests.get(0).get("id").asLong());
        assertEquals("Alpha", requests.get(0).get("name").asString());
        assertEquals("octo_cat", requests.get(0).get("owner").asString());
        assertEquals(6, requests.get(0).get("hosts").asInt());
        assertEquals("2026-03-01T08:00:00Z", requests.get(0).get("requestedAt").asString());
        assertEquals(other, requests.get(1).get("id").asLong());

        String[][] adminOnly = {{"GET", "/admin/deletion-requests"}, {"POST", pending + "/approve"},
                {"DELETE", pending}};
        for (String[] call : adminOnly) {
            assertEquals(403, panel(OWNER, call[0], call[1], null).statusCode(), call[0] + call[1]);
            assertEquals(401, send(request("/v1/panel" + call[1]).method(call[0], HttpRequest.BodyPublishers.noBody()))
                    .statusCode(), call[0] + call[1]);
        }

        assertEquals(204, panel(OWNER, "DELETE", request, null).statusCode());
        assertEquals(404, panel(ADMIN, "POST", pending + "/approve", null).statusCode());
        assertEquals(204, panel(OWNER, "POST", request, null).statusCode());
        assertEquals(204, panel(ADMIN, "DELETE", pending, null).statusCode());
        assertEquals(404, panel(ADMIN, "POST", pending + "/approve", null).statusCode());
        assertEquals(1, count("services WHERE deletion_requested_at IS NULL AND id = " + id));
        assertEquals(1, count("service_charts WHERE service_id = " + id));
        assertEquals(1, count("rollup_platforms WHERE service_id = " + id));
        assertEquals(1, count("rollup_charts WHERE service_id = " + id));

        assertEquals(204, panel(OWNER, "POST", request, null).statusCode());
        assertEquals(204, panel(ADMIN, "POST", pending + "/approve", null).statusCode());
        assertEquals(404, get("/v1/services/" + id).statusCode());
        assertEquals(0, count("services WHERE id = " + id));
        assertEquals(0, count("service_charts WHERE service_id = " + id));
        assertEquals(0, count("rollup_platforms WHERE service_id = " + id));
        assertEquals(0, count("rollup_charts WHERE service_id = " + id));
        assertEquals(1, count("submissions WHERE service_id = " + id));
        assertEquals("unknown service", submit(id).body());
        assertEquals(1, count("services WHERE id = " + other));
    }

    @Test
    void linksBstatsIdsOnlyWhenAnAdministratorApprovesThem() throws Exception {
        start(TOKEN);
        assertEquals(204, panel(OWNER, "PUT", "/user", "{\"login\":\"octo_cat\"}").statusCode());
        long id = create(OWNER, "Alpha", "public");
        long other = create(STRANGER, "Beta", "public");
        String links = "/services/" + id + "/bstats/";
        String otherLinks = "/services/" + other + "/bstats/";
        String pending = "/admin/bstats-links/" + id + "/";
        String otherPending = "/admin/bstats-links/" + other + "/";
        assertEquals(JSON.readTree("[]"), json(panel(OWNER, "GET", "/services", null)).get(0).get("bstats"));
        assertEquals(JSON.readTree("[]"), json(get("/v1/services/" + id)).get("bstats"));

        assertEquals(404, panel(STRANGER, "PUT", links + 33120, null).statusCode());
        assertEquals(404, panel(STRANGER, "DELETE", links + 33120, null).statusCode());
        assertEquals(400, panel(OWNER, "PUT", links + 0, null).statusCode());
        assertEquals(204, panel(OWNER, "PUT", links + 33453, null).statusCode());
        assertEquals(204, panel(OWNER, "PUT", links + 33120, null).statusCode());
        assertEquals(204, panel(STRANGER, "PUT", otherLinks + 33120, null).statusCode());
        jdbc.update("UPDATE bstats_links SET requested_at = '2026-03-02 08:00:00'");
        jdbc.update("UPDATE bstats_links SET requested_at = '2026-03-01 08:00:00' WHERE bstats_id = 33453");
        assertEquals(204, panel(OWNER, "PUT", links + 33453, null).statusCode());
        assertEquals(JSON.readTree("[{\"id\":33120,\"approved\":false},{\"id\":33453,\"approved\":false}]"),
                json(panel(OWNER, "GET", "/services", null)).get(0).get("bstats"));
        assertEquals(JSON.readTree("[]"), json(get("/v1/services/" + id)).get("bstats"));

        JsonNode requests = json(panel(ADMIN, "GET", "/admin/bstats-links", null));
        assertEquals(3, requests.size());
        assertEquals(id, requests.get(0).get("serviceId").asLong());
        assertEquals("Alpha", requests.get(0).get("name").asString());
        assertEquals("octo_cat", requests.get(0).get("owner").asString());
        assertEquals(33453, requests.get(0).get("bstatsId").asInt());
        assertEquals("2026-03-01T08:00:00Z", requests.get(0).get("requestedAt").asString());

        String[][] adminOnly = {{"GET", "/admin/bstats-links"}, {"POST", pending + "33120/approve"},
                {"DELETE", pending + 33120}};
        for (String[] call : adminOnly) {
            assertEquals(403, panel(OWNER, call[0], call[1], null).statusCode(), call[0] + call[1]);
            assertEquals(401, send(request("/v1/panel" + call[1]).method(call[0], HttpRequest.BodyPublishers.noBody()))
                    .statusCode(), call[0] + call[1]);
        }

        assertEquals(404, panel(ADMIN, "POST", pending + "5/approve", null).statusCode());
        assertEquals(404, panel(ADMIN, "DELETE", pending + 5, null).statusCode());
        assertEquals(204, panel(ADMIN, "POST", pending + "33120/approve", null).statusCode());
        assertEquals(404, panel(ADMIN, "POST", pending + "33120/approve", null).statusCode());
        assertEquals(404, panel(ADMIN, "DELETE", pending + 33120, null).statusCode());
        assertEquals(409, panel(ADMIN, "POST", otherPending + "33120/approve", null).statusCode());
        assertEquals(1, count("bstats_links WHERE approved_at IS NULL AND service_id = " + other));
        assertEquals(204, panel(STRANGER, "DELETE", otherLinks + 33120, null).statusCode());
        assertEquals(409, panel(STRANGER, "PUT", otherLinks + 33120, null).statusCode());
        assertEquals(204, panel(STRANGER, "PUT", otherLinks + 5, null).statusCode());
        assertEquals(204, panel(ADMIN, "DELETE", otherPending + 5, null).statusCode());
        assertEquals(0, count("bstats_links WHERE service_id = " + other));

        assertEquals(204, panel(ADMIN, "POST", pending + "33453/approve", null).statusCode());
        assertEquals(JSON.readTree("[33120,33453]"), json(get("/v1/services/" + id)).get("bstats"));
        assertEquals(JSON.readTree("[{\"id\":33120,\"approved\":true},{\"id\":33453,\"approved\":true}]"),
                json(panel(OWNER, "GET", "/services", null)).get(0).get("bstats"));

        for (int bstatsId = 1; bstatsId <= 6; bstatsId++)
            assertEquals(204, panel(OWNER, "PUT", links + bstatsId, null).statusCode());
        assertEquals(409, panel(OWNER, "PUT", links + 7, null).statusCode());
        assertEquals(204, panel(OWNER, "PUT", links + 1, null).statusCode());
        assertEquals(204, panel(OWNER, "DELETE", links + 33453, null).statusCode());
        assertEquals(204, panel(OWNER, "DELETE", links + 33453, null).statusCode());
        assertEquals(JSON.readTree("[33120]"), json(get("/v1/services/" + id)).get("bstats"));

        assertEquals(204, panel(STRANGER, "PUT", otherLinks + 5, null).statusCode());
        assertEquals(204, panel(OWNER, "POST", "/services/" + id + "/deletion-request", null).statusCode());
        assertEquals(204, panel(ADMIN, "POST", "/admin/deletion-requests/" + id + "/approve", null).statusCode());
        assertEquals(0, count("bstats_links WHERE service_id = " + id));
        assertEquals(1, count("bstats_links WHERE service_id = " + other));
        assertEquals(204, panel(STRANGER, "PUT", otherLinks + 33120, null).statusCode());
    }

    @Test
    void drawsAnotherIdOnACollisionButNotOnATakenName() throws Exception {
        start(TOKEN);
        Iterator<Integer> draws = List.of(11_111_111, 11_111_111, 22_222_222, 33_333_333).iterator();
        ReflectionTestUtils.setField(context.getBean(PanelController.class), "random", new SecureRandom() {
            @Override
            public int nextInt(int origin, int bound) {
                return draws.next();
            }
        });
        assertEquals(11_111_111, create(OWNER, "Alpha", "public"));
        assertEquals(22_222_222, create(OWNER, "Beta", "public"));
        assertEquals(409, panel(OWNER, "POST", "/services", service("Alpha", "public")).statusCode());
        assertFalse(draws.hasNext());
    }

    @Test
    void hidesPrivateServicesAndHiddenCharts() throws Exception {
        start(TOKEN);
        long open = create(OWNER, "Open", "public");
        long unlisted = create(OWNER, "Unlisted", "unlisted");
        long secret = create(OWNER, "Secret", "private");
        String charts = "[" + chart("shown", "simple_pie", true) + "," + chart("hidden", "single_line", false) + "]";
        assertEquals(204, panel(OWNER, "PUT", "/services/" + open + "/charts", charts).statusCode());

        HttpResponse<String> denied = get("/v1/services/" + secret);
        assertEquals(404, denied.statusCode());
        assertEquals(denied.body(), as(STRANGER, "/v1/services/" + secret).body());
        assertEquals(json(denied).get("detail"), json(get("/v1/services/999999")).get("detail"));
        assertEquals(200, as(OWNER, "/v1/services/" + secret).statusCode());
        for (String path : new String[]{"/history", "/charts", "/charts/$os/history"}) {
            assertEquals(404, get("/v1/services/" + secret + path).statusCode(), path);
            assertEquals(200, as(OWNER, "/v1/services/" + secret + path).statusCode(), path);
        }

        assertEquals(200, get("/v1/services/" + unlisted).statusCode());
        JsonNode list = json(get("/v1/services"));
        assertEquals(1, list.get("total").asInt());
        assertEquals("Open", list.get("services").get(0).get("name").asString());

        String detail = "/v1/services/" + open;
        assertEquals(List.of("shown"), ids(json(get(detail))));
        assertEquals(List.of("shown"), ids(json(as(STRANGER, detail))));
        assertEquals(List.of("shown", "hidden"), ids(json(as(OWNER, detail))));
        assertFalse(json(get(detail + "/charts")).has("hidden"));
        assertTrue(json(get(detail + "/charts")).has("shown"));
        assertTrue(json(as(OWNER, detail + "/charts")).has("hidden"));
        assertEquals(404, get(detail + "/charts/hidden/history").statusCode());
        assertEquals(200, as(OWNER, detail + "/charts/hidden/history").statusCode());
        assertEquals(404, as(OWNER, detail + "/charts/nope/history").statusCode());

        assertEquals("public, max-age=300", cache(get(detail)));
        assertEquals("private, no-store", cache(as(OWNER, detail)));
        assertEquals("*", send(request(detail).header("Origin", "https://example.org")).headers()
                .firstValue("Access-Control-Allow-Origin").orElseThrow());
    }

    @Test
    void rejectsBadPanelCredentials() throws Exception {
        start(TOKEN);
        String bearer = "Bearer " + TOKEN;
        String[][] credentials = {{null, "1"}, {"Bearer wrong", "1"}, {TOKEN, "1"}, {bearer, null}, {bearer, "0"},
                {bearer, "-1"}, {bearer, "abc"}, {bearer, "99999999999999999999"}};
        for (String[] pair : credentials) {
            assertEquals(401, send(credentials(request("/v1/panel/services"), pair)).statusCode(), pair[0] + pair[1]);
            if (pair[0] != null)
                assertEquals(401, send(credentials(request("/v1/services"), pair)).statusCode(), pair[0] + pair[1]);
        }
        assertEquals(200, get("/v1/services").statusCode());
    }

    @Test
    void disablesThePanelWithABlankToken() throws Exception {
        start("");
        for (String header : new String[]{"Bearer ", "Bearer", "Bearer x"}) {
            String[] pair = {header, "1"};
            assertEquals(401, send(credentials(request("/v1/panel/services"), pair)).statusCode(), header);
            assertEquals(401, send(credentials(request("/v1/services"), pair)).statusCode(), header);
        }
        // The server trims header values, so the exact empty bearer is checked without it.
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer ");
        request.addHeader("X-Quipu-User", "1");
        assertThrows(ResponseStatusException.class, () -> new PanelAuth("", Set.of()).require(request));
        assertEquals(200, get("/v1/services").statusCode());
    }

    @Test
    void readsFiguresAndHistory() throws Exception {
        start(TOKEN);
        long id = create(OWNER, "Figures", "public");
        row(id, EARLIER, "", 2, 10);
        row(id, EARLIER, "bukkit", 2, 9);
        row(id, EARLIER, "velocity", 1, 1);
        row(id, EARLIER, "$server", 2, 9);
        row(id, EARLIER, "$proxy", 1, 1);
        row(id, WINDOW, "", 5, 21);
        row(id, WINDOW, "bukkit", 5, 21);
        row(id, WINDOW, "$server", 5, 21);
        row(id, DONE.minusDays(2), "", 9, 4);
        value(id, EARLIER, "$os", "bukkit", "Linux", 2);
        value(id, EARLIER, "$os", "velocity", "Linux", 1);
        value(id, WINDOW, "$os", "bukkit", "Windows", 5);
        String path = "/v1/services/" + id;

        JsonNode detail = json(get(path));
        assertEquals("2026-03-20T11:30:00Z", detail.get("window").asString());
        assertEquals(5, detail.get("hosts").asInt());
        assertEquals(21, detail.get("players").asInt());
        assertEquals(1, detail.get("platforms").size());
        assertEquals("bukkit", detail.get("platforms").get(0).get("platform").asString());
        assertEquals(9, detail.get("recordHosts").get("value").asInt());
        assertEquals("2026-03-18T12:00:00Z", detail.get("recordHosts").get("at").asString());
        assertEquals(21, detail.get("recordPlayers").get("value").asInt());

        assertEquals(List.of("2026-03-18T12:00:00Z 9 4", "2026-03-20T11:00:00Z 4 16"),
                points(path + "/history?range=7d", false));
        assertEquals(List.of("2026-03-20T11:00:00Z 2 10", "2026-03-20T11:30:00Z 5 21"),
                points(path + "/history?range=24h", false));
        // The average is over the two windows with a row, not the 48 of the day.
        assertEquals(List.of("2026-03-18T00:00:00Z 9 4", "2026-03-20T00:00:00Z 4 16"), points(path + "/history", false));
        assertEquals(List.of("2026-03-20T00:00:00Z 1 1"), points(path + "/history?family=proxy", false));
        assertEquals(List.of("2026-03-20T00:00:00Z 4 15"), points(path + "/history?platform=bukkit", false));

        JsonNode now = json(get(path + "/charts"));
        assertEquals(Aggregation.BUILT_IN.size(), now.size());
        assertEquals("Windows", now.get("$os").get(0).get("label").asString());
        assertEquals(0, now.get("$country").size());
        assertEquals(0, json(get(path + "/charts?family=proxy")).get("$os").size());

        // Linux: 3 over two windows. Windows: 5 over the same two.
        assertEquals(List.of("2026-03-20T00:00:00Z Windows 3", "2026-03-20T00:00:00Z Linux 2"),
                points(path + "/charts/$os/history", true));
        assertEquals(List.of("2026-03-20T00:00:00Z Linux 1"), points(path + "/charts/$os/history?family=proxy", true));
        assertEquals(List.of("2026-03-20T00:00:00Z Windows 3", "2026-03-20T00:00:00Z Linux 1"),
                points(path + "/charts/$os/history?platform=bukkit", true));

        for (String query : new String[]{"/history?range=2d", "/history?platform=nope", "/history?family=nope",
                "/history?platform=bukkit&family=server", "/charts?platform=", "/charts/$os/history?range=x"})
            assertEquals(400, get(path + query).statusCode(), query);
        assertEquals(404, get(path + "/charts/nope/history").statusCode());
    }

    @Test
    void searchesAndOrdersPublicServices() throws Exception {
        start(TOKEN);
        create(OWNER, "100% pure", "public");
        long second = create(OWNER, "100x pure", "public");
        create(OWNER, "snake_case", "public");
        create(OWNER, "snakeXcase", "public");
        row(second, WINDOW, "", 3, 8);

        assertEquals(List.of("100% pure"), names("?q=0%25"));
        assertEquals(List.of("snake_case"), names("?q=e_c"));
        assertEquals(List.of(), names("?q=%5C"));
        assertEquals(List.of("100x pure", "100% pure"), names("?q=pure"));
        assertEquals(List.of(), names("?page=1"));
        assertEquals(400, get("/v1/services?page=-1").statusCode());
        assertEquals(400, get("/v1/services?page=x").statusCode());
    }

    private void start(String token) throws InterruptedException {
        SpringApplication application = new SpringApplication(QuipuBackend.class);
        application.addInitializers(initialized -> ((GenericApplicationContext) initialized).registerBean("fixedClock",
                Clock.class, () -> Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
                definition -> definition.setPrimary(true)));
        context = application.run("--server.port=0", "--quipu.panel-token=" + token,
                "--quipu.admins= " + ADMIN + ", 4",
                "--spring.datasource.url=" + dataSource.getUrl(),
                "--spring.datasource.username=" + dataSource.getUsername(),
                "--spring.datasource.password=" + dataSource.getPassword());
        base = "http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port");
        for (int i = 0; i < 500 && !DONE.equals(Rollup.doneUntil(jdbc)); i++) Thread.sleep(10);
        assertEquals(DONE, Rollup.doneUntil(jdbc));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder credentials(HttpRequest.Builder request, String[] pair) {
        if (pair[0] != null) request.header("Authorization", pair[0]);
        if (pair[1] != null) request.header("X-Quipu-User", pair[1]);
        return request;
    }

    private HttpRequest.Builder authenticated(long user, String path) {
        return credentials(request(path), new String[]{"Bearer " + TOKEN, String.valueOf(user)});
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return send(request(path));
    }

    private HttpResponse<String> as(long user, String path) throws IOException, InterruptedException {
        return send(authenticated(user, path));
    }

    private HttpResponse<String> panel(long user, String method, String path, String body)
            throws IOException, InterruptedException {
        return send(authenticated(user, "/v1/panel" + path).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)));
    }

    private HttpResponse<String> submit(long service) throws IOException, InterruptedException {
        String example = new String(getClass().getResourceAsStream("/examples/bukkit-all-chart-types.json")
                .readAllBytes()).replace("\"id\": 4210", "\"id\": " + service);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(body)) {
            gzip.write(example.getBytes());
        }
        return send(request("/v1/data/bukkit").header("Content-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())));
    }

    private long create(long user, String name, String visibility) throws IOException, InterruptedException {
        HttpResponse<String> response = panel(user, "POST", "/services", service(name, visibility));
        assertEquals(201, response.statusCode(), response.body());
        return json(response).get("id").asLong();
    }

    private static String service(String name, String visibility) {
        return "{\"name\":\"" + name + "\",\"visibility\":\"" + visibility + "\"}";
    }

    private static String chart(String id, String type, boolean visible) {
        return "{\"id\":\"" + id + "\",\"title\":\"" + id + "\",\"type\":\"" + type + "\",\"visible\":" + visible + "}";
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    private static String cache(HttpResponse<String> response) {
        return response.headers().firstValue("Cache-Control").orElseThrow();
    }

    private static List<String> ids(JsonNode detail) {
        List<String> ids = new ArrayList<>();
        for (JsonNode chart : detail.get("charts")) ids.add(chart.get("id").asString());
        return ids;
    }

    private List<String> names(String query) throws IOException, InterruptedException {
        List<String> names = new ArrayList<>();
        for (JsonNode service : json(get("/v1/services" + query)).get("services"))
            names.add(service.get("name").asString());
        return names;
    }

    private List<String> points(String path, boolean chart) throws IOException, InterruptedException {
        List<String> points = new ArrayList<>();
        for (JsonNode point : json(get(path)))
            points.add(point.get("at").asString() + " " + (chart
                    ? point.get("label").asString() + " " + point.get("value").asLong()
                    : point.get("hosts").asLong() + " " + point.get("players").asLong()));
        return points;
    }

    private void row(long service, LocalDateTime window, String platform, int hosts, int players) {
        jdbc.update("INSERT INTO rollup_platforms (service_id, window_start, platform, hosts, submissions, players) "
                + "VALUES (?, ?, ?, ?, ?, ?)", service, window, platform, hosts, hosts, players);
    }

    private void value(long service, LocalDateTime window, String chart, String platform, String label, int value) {
        jdbc.update("INSERT INTO rollup_charts (service_id, window_start, chart_id, platform, label, sublabel, value) "
                + "VALUES (?, ?, ?, ?, ?, '', ?)", service, window, chart, platform, label, value);
    }

    private int count(String from) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }
}
