package org.quipumetrics.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SubmissionControllerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SubmissionController controller = new SubmissionController(new RateLimiter(), jdbc);

    @BeforeEach
    void storesOneRow() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    }

    @ParameterizedTest
    @CsvSource({"bukkit,bukkit-minimal", "bukkit,bukkit-all-chart-types", "velocity,velocity-proxy",
            "fabric,fabric-mod", "other,non-jvm-client"})
    void acceptsEveryProtocolExample(String platform, String example) throws IOException {
        assertEquals(202, post(platform, gzip(example(example))));
        verify(jdbc).update(anyString(), any(Object[].class));
    }

    @Test
    void rejectsBadInputWithoutStoringIt() throws IOException {
        byte[] valid = example("bukkit-minimal");
        assertEquals(400, post("nope", gzip(valid)));
        assertEquals(400, post("bukkit", valid));
        assertEquals(400, post("bukkit", gzip("{}".getBytes())));
        assertEquals(400, post("bukkit", gzip("{".getBytes())));
        assertEquals(400, post("bukkit", gzip(new byte[0])));
        assertEquals(400, post("bukkit", gzip(new String(valid)
                .replaceFirst("(\"serverUUID\"\\s*:\\s*\")[^\"]+", "$1nope").getBytes())));
        assertEquals(413, post("bukkit", gzip(new byte[10_000_000])));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void rejectsAnUnknownService() throws IOException {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertEquals(400, post("bukkit", gzip(example("bukkit-minimal"))));
    }

    @Test
    void limitsOneServerAcrossServices() throws IOException {
        byte[] body = gzip(example("bukkit-minimal"));
        for (int i = 0; i < RateLimiter.PER_SERVER; i++) assertEquals(202, post("bukkit", body));
        assertEquals(429, post("bukkit", body));
    }

    private int post(String platform, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Content-Encoding", "gzip");
        request.setContent(body);
        return controller.submit(platform, request).getStatusCode().value();
    }

    private byte[] example(String name) throws IOException {
        return getClass().getResourceAsStream("/examples/" + name + ".json").readAllBytes();
    }

    private byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(body);
        }
        return out.toByteArray();
    }
}
