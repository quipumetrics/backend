package org.quipumetrics.backend;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.zip.GZIPInputStream;

@RestController
@RequiredArgsConstructor
class SubmissionController {

    private static final int MAX_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Schema SCHEMA = SchemaRegistry
            .withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(SubmissionController.class.getResourceAsStream("/submission.schema.json"));

    private final RateLimiter limiter;
    private final JdbcTemplate jdbc;

    @PostMapping("/v1/data/{platform}")
    ResponseEntity<String> submit(@PathVariable String platform, HttpServletRequest request) {
        if (!limiter.allow("address:" + request.getRemoteAddr(), RateLimiter.PER_ADDRESS))
            return reply(HttpStatus.TOO_MANY_REQUESTS, "rate limited");
        if (!Platforms.isKey(platform)) return reply(HttpStatus.BAD_REQUEST, "unknown platform");
        if (!"gzip".equalsIgnoreCase(request.getHeader("Content-Encoding")))
            return reply(HttpStatus.BAD_REQUEST, "body must be gzip");

        JsonNode payload;
        try (GZIPInputStream in = new GZIPInputStream(request.getInputStream())) {
            // Bounded after decompression, so a gzip bomb never expands in memory.
            byte[] body = in.readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) return reply(HttpStatus.CONTENT_TOO_LARGE, "payload too large");
            payload = JSON.readTree(body);
        } catch (IOException | JacksonException e) {
            return reply(HttpStatus.BAD_REQUEST, "malformed body");
        }
        if (!SCHEMA.validate(payload).isEmpty())
            return reply(HttpStatus.BAD_REQUEST, "payload does not match the schema");

        String serverUuid = payload.get("serverUUID").asString();
        if (!limiter.allow("server:" + serverUuid.toLowerCase(), RateLimiter.PER_SERVER))
            return reply(HttpStatus.TOO_MANY_REQUESTS, "rate limited");

        // The id is bound as a decimal: the schema has no upper bound and an oversized one must not fail.
        int stored = jdbc.update("INSERT INTO submissions (platform, service_id, server_uuid, country, payload) "
                        + "SELECT ?, id, ?, ?, ? FROM services WHERE id = ?",
                platform, serverUuid, country(request.getHeader("CF-IPCountry")), payload.toString(),
                payload.get("service").get("id").decimalValue());
        if (stored == 0) return reply(HttpStatus.BAD_REQUEST, "unknown service");
        return reply(HttpStatus.ACCEPTED, "accepted");
    }

    private String country(String header) {
        // Cloudflare sends XX when it does not know.
        return header != null && header.matches("[A-Z]{2}") && !header.equals("XX") ? header : null;
    }

    private ResponseEntity<String> reply(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(message);
    }
}
