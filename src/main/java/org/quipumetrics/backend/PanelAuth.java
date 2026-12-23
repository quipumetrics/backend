package org.quipumetrics.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** The web server authenticates with a shared token and names the user it acts for. */
@Component
class PanelAuth {

    private final byte[] expected;
    private final boolean enabled;

    PanelAuth(@Value("${quipu.panel-token:}") String token) {
        expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        enabled = !token.isBlank();
    }

    /** The authenticated user, or null without an Authorization header. */
    Long user(HttpServletRequest request) {
        return request.getHeader("Authorization") == null ? null : require(request);
    }

    long require(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (enabled && header != null
                && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
            try {
                long user = Long.parseLong(request.getHeader("X-Quipu-User"));
                if (user > 0) return user;
            } catch (NumberFormatException e) {
                // Missing or not a number: rejected below.
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid panel credentials");
    }
}
