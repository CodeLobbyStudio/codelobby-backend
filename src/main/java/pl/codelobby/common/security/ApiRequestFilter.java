package pl.codelobby.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import pl.codelobby.common.error.ApiErrorResponse;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

/** Limits requests before JSON binding, password hashing, persistence or sandbox admission. */
public final class ApiRequestFilter extends OncePerRequestFilter {
    static final int MAX_API_BYTES = 8 * 1024 * 1024;
    static final int MAX_AUTH_BYTES = 16 * 1024;
    private final RequestBudget budget = new RequestBudget();
    private final JsonMapper json =
            JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !path(request).startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!"POST".equals(request.getMethod())) {
            if (!(authentication instanceof JwtAuthenticationToken)) {
                chain.doFilter(request, response);
                return;
            }
            try (var read = budget.acquire(RequestBudget.Scope.READ, authentication.getName())) {
                if (read == null) limited(response);
                else chain.doFilter(request, response);
            }
            return;
        }
        String path = path(request);
        boolean login = path.equals("/api/auth/login");
        boolean register = path.equals("/api/auth/register");
        // Leave unauthenticated protected requests to Spring Security; never consume their bodies.
        if (!login && !register && !(authentication instanceof JwtAuthenticationToken)) {
            chain.doFilter(request, response);
            return;
        }
        String identity = login || register ? request.getRemoteAddr() : authentication.getName();
        var scope = scope(path);
        try (var admission = budget.acquire(scope, identity)) {
            if (admission == null) {
                limited(response);
                return;
            }
            int maximum = login || register ? MAX_AUTH_BYTES : MAX_API_BYTES;
            if (request.getContentLengthLong() > maximum) {
                reject(response, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the allowed size");
                return;
            }
            String encoding = request.getHeader("Content-Encoding");
            if (encoding != null && !encoding.equalsIgnoreCase("identity")) {
                reject(
                        response,
                        415,
                        "INVALID_REQUEST_BODY",
                        "Only uncompressed UTF-8 JSON is supported");
                return;
            }
            if (request.getContentType() != null) {
                try {
                    var type = MediaType.parseMediaType(request.getContentType());
                    if (type.getCharset() != null
                            && !type.getCharset().equals(StandardCharsets.UTF_8)) {
                        reject(
                                response,
                                415,
                                "INVALID_REQUEST_BODY",
                                "Only UTF-8 JSON is supported");
                        return;
                    }
                } catch (IllegalArgumentException invalidType) {
                    reject(response, 415, "INVALID_REQUEST_BODY", "Invalid content type");
                    return;
                }
            }
            byte[] body = request.getInputStream().readNBytes(maximum + 1);
            if (body.length > maximum) {
                reject(response, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the allowed size");
                return;
            }
            var bounded = new BodyRequest(request, body);
            if (!login) {
                chain.doFilter(bounded, response);
                return;
            }
            String account;
            try {
                var input = json.readTree(body);
                var email = input == null ? null : input.get("email");
                account =
                        email != null && email.isString()
                                ? email.asString().trim().toLowerCase(Locale.ROOT)
                                : "";
            } catch (RuntimeException invalidJson) {
                reject(response, 400, "INVALID_REQUEST_BODY", "Request body is missing or invalid");
                return;
            }
            try (var attempt =
                    budget.acquire(
                            RequestBudget.Scope.LOGIN_ACCOUNT, identity + ":" + digest(account))) {
                if (attempt == null) limited(response);
                else chain.doFilter(bounded, response);
            }
        }
    }

    private static RequestBudget.Scope scope(String path) {
        if (path.equals("/api/auth/login")) return RequestBudget.Scope.LOGIN;
        if (path.equals("/api/auth/register")) return RequestBudget.Scope.REGISTER;
        if (path.endsWith("/run") || path.endsWith("/evaluation") || path.endsWith("/submission"))
            return RequestBudget.Scope.EXECUTION;
        if (path.equals("/api/lobbies/join")) return RequestBudget.Scope.JOIN;
        return RequestBudget.Scope.WRITE;
    }

    private static String path(HttpServletRequest request) {
        // Servlet paths are decoded by the container; raw encoded URLs must not bypass limits.
        return request.getServletPath().isEmpty()
                ? request.getRequestURI().substring(request.getContextPath().length())
                : request.getServletPath();
    }

    private void limited(HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", "60");
        reject(response, 429, "RATE_LIMIT_EXCEEDED", "Too many requests; wait before trying again");
    }

    private void reject(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(
                response.getOutputStream(), new ApiErrorResponse(code, message, Instant.now()));
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    private static final class BodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        BodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public String getCharacterEncoding() {
            return StandardCharsets.UTF_8.name();
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(
                    new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public ServletInputStream getInputStream() {
            var input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] bytes, int offset, int length) {
                    return input.read(bytes, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Synchronous JSON requests only");
                }
            };
        }
    }
}
