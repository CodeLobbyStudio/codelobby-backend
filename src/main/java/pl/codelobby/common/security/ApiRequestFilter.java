package pl.codelobby.common.security;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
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
    private static final java.util.regex.Pattern EVENTS = java.util.regex.Pattern.compile("/api/lobbies/\\d+/events");
    /** A page collecting its session after signing in with a provider (Google, GitHub). */
    private static final java.util.regex.Pattern PROVIDER_SESSION =
            java.util.regex.Pattern.compile("/api/auth/[a-z]+/session");
    private final RequestBudget budget;
    private final JsonMapper json =
            JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    public ApiRequestFilter() {
        this(new RequestBudget());
    }

    ApiRequestFilter(RequestBudget budget) {
        this.budget = budget;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !path(request).startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = path(request);
        boolean get = "GET".equals(request.getMethod());
        boolean events = get && EVENTS.matcher(path).matches();
        // Lobby reads carry a shallow ETag: the browser may keep them but must revalidate (304).
        response.setHeader("Cache-Control", get && !events
                && (path.equals("/api/lobbies") || path.startsWith("/api/lobbies/")) ? "no-cache, private" : "no-store");
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (events && authentication instanceof JwtAuthenticationToken) {
            stream(request, response, chain, authentication.getName());
            return;
        }
        boolean draft = "PUT".equals(request.getMethod()) && path.matches("/api/lobbies/\\d+/tasks/\\d+/draft");
        // Saving an edited task carries a whole project, so it gets the same limits as creating one.
        boolean taskUpdate = "PUT".equals(request.getMethod()) && path.matches("/api/tasks/\\d+");
        // Deleting changes data like a POST does; it never takes one of the many read permits.
        boolean delete = "DELETE".equals(request.getMethod());
        if (!"POST".equals(request.getMethod()) && !draft && !taskUpdate && !delete) {
            if (!(authentication instanceof JwtAuthenticationToken)) {
                chain.doFilter(request, response);
                return;
            }
            try (var read = budget.acquire(RequestBudget.Scope.READ, authentication.getName())) {
                if (read == null) limited(response, RequestBudget.Scope.READ, authentication.getName());
                else chain.doFilter(request, response);
            }
            return;
        }
        boolean login = path.equals("/api/auth/login");
        boolean register = path.equals("/api/auth/register");
        // Signing in with a provider: limited like a login, by address (there is no e-mail in the body).
        boolean provider = PROVIDER_SESSION.matcher(path).matches();
        // Links and codes from e-mails and asking for one: before there is a session, limited by address.
        boolean emailLink = path.startsWith("/api/auth/email/") || path.startsWith("/api/auth/password/")
                || path.equals("/api/auth/refresh") || path.equals("/api/auth/logout");
        boolean signIn = login || register || provider || emailLink;
        // Leave unauthenticated protected requests to Spring Security; never consume their bodies.
        if (!signIn && !(authentication instanceof JwtAuthenticationToken)) {
            chain.doFilter(request, response);
            return;
        }
        String identity = signIn ? request.getRemoteAddr() : authentication.getName();
        var scope = draft ? RequestBudget.Scope.DRAFT : scope(path);
        try (var admission = budget.acquire(scope, identity)) {
            if (admission == null) {
                limited(response, scope, identity);
                return;
            }
            int maximum = signIn ? MAX_AUTH_BYTES : MAX_API_BYTES;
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
            String key = identity + ":" + digest(account);
            try (var attempt = budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, key)) {
                if (attempt == null) limited(response, RequestBudget.Scope.LOGIN_ACCOUNT, key);
                else chain.doFilter(bounded, response);
            }
        }
    }

    /**
     * An event stream stays open for up to half an hour. It holds a STREAM permit (a few per user)
     * until the asynchronous response ends, never one of the READ permits used by ordinary polling.
     */
    private void stream(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
            String user) throws ServletException, IOException {
        var lease = budget.acquire(RequestBudget.Scope.STREAM, user);
        if (lease == null) {
            limited(response, RequestBudget.Scope.STREAM, user);
            return;
        }
        boolean handedOver = false;
        try {
            chain.doFilter(request, response);
            if (request.isAsyncStarted()) {
                request.getAsyncContext().addListener(new AsyncListener() {
                    @Override public void onComplete(AsyncEvent event) { lease.close(); }
                    @Override public void onTimeout(AsyncEvent event) { lease.close(); }
                    @Override public void onError(AsyncEvent event) { lease.close(); }
                    @Override public void onStartAsync(AsyncEvent event) {}
                });
                handedOver = true;
            }
        } finally {
            if (!handedOver) lease.close();
        }
    }

    private static RequestBudget.Scope scope(String path) {
        if (path.equals("/api/auth/login") || PROVIDER_SESSION.matcher(path).matches()
                || path.equals("/api/auth/email/verify") || path.equals("/api/auth/email/code/verify")
                || path.equals("/api/auth/password/reset")) {
            return RequestBudget.Scope.LOGIN;
        }
        if (path.equals("/api/auth/refresh") || path.equals("/api/auth/logout")) return RequestBudget.Scope.SESSION;
        // They send an e-mail: limited like registering.
        if (path.equals("/api/auth/register") || path.equals("/api/auth/password/forgot")
                || path.equals("/api/auth/email/code") || path.equals("/api/auth/email/code/resend")) {
            return RequestBudget.Scope.REGISTER;
        }
        if (path.equals("/api/auth/email/start")) return RequestBudget.Scope.EMAIL_START;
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

    private void limited(HttpServletResponse response, RequestBudget.Scope scope, String identity)
            throws IOException {
        response.setHeader("Retry-After", Long.toString(budget.retryAfterSeconds(scope, identity)));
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
