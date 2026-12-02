package pl.codelobby.common.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

class ApiRequestFilterTest {
    private final ApiRequestFilter filter = new ApiRequestFilter();

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void loginLimitNormalizesAccountAndIgnoresSpoofedForwardingHeaders() throws Exception {
        for (int i = 0; i < 11; i++) {
            var request =
                    request(
                            "/api/auth/login",
                            "{\"email\":\" USER@example.test \",\"password\":\"wrong\"}");
            request.addHeader("X-Forwarded-For", "192.0.2." + i);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> {});
            assertEquals(i < 10 ? 200 : 429, response.getStatus());
            if (i == 10) {
                assertEquals("60", response.getHeader("Retry-After"));
                assertTrue(response.getContentAsString().contains("RATE_LIMIT_EXCEEDED"));
            }
        }
        var another = new MockHttpServletResponse();
        filter.doFilter(
                request("/api/auth/login", "{\"email\":\"other@example.test\"}"),
                another,
                (req, res) -> {});
        assertEquals(200, another.getStatus());
    }

    @Test
    void capsLoginWithChangingUsernamesBeforePasswordHashing() throws Exception {
        for (int i = 0; i < 121; i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(
                    request("/api/auth/login", "{\"email\":\"user" + i + "@example.test\"}"),
                    response,
                    (req, res) -> {});
            assertEquals(i < 120 ? 200 : 429, response.getStatus());
        }
    }

    @Test
    void boundsAuthenticatedReadsWithoutThrottlingAnotherUsersPolling() throws Exception {
        authenticate("one");
        for (int i = 0; i < 601; i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(
                    new MockHttpServletRequest("GET", "/api/lobbies"), response, (req, res) -> {});
            assertEquals(i < 600 ? 200 : 429, response.getStatus());
        }
        authenticate("two");
        var other = new MockHttpServletResponse();
        filter.doFilter(
                new MockHttpServletRequest("GET", "/api/lobbies/1/submissions/1/grading"),
                other,
                (req, res) -> {});
        assertEquals(200, other.getStatus());
    }

    @Test
    void rejectsOversizedChunkedBodyAndDoesNotCallApplication() throws Exception {
        var request =
                new MockHttpServletRequest("POST", "/api/auth/login") {
                    @Override
                    public long getContentLengthLong() {
                        return -1;
                    }
                };
        request.setContent(new byte[ApiRequestFilter.MAX_AUTH_BYTES + 1]);
        var response = new MockHttpServletResponse();
        filter.doFilter(
                request, response, (req, res) -> fail("Oversized body reached authentication"));
        assertEquals(413, response.getStatus());
    }

    @Test
    void rejectsOversizedDeclaredApiBodyBeforeReadingIt() throws Exception {
        authenticate("one");
        var request =
                new MockHttpServletRequest("POST", "/api/tasks") {
                    @Override
                    public long getContentLengthLong() {
                        return ApiRequestFilter.MAX_API_BYTES + 1L;
                    }

                    @Override
                    public org.springframework.mock.web.DelegatingServletInputStream
                            getInputStream() {
                        fail("Declared oversized body should not be read");
                        return null;
                    }
                };
        var response = new MockHttpServletResponse();
        filter.doFilter(
                request, response, (req, res) -> fail("Oversized request reached application"));
        assertEquals(413, response.getStatus());
    }

    @Test
    void onlyOneRunOrSubmitPerUserAndReleaseSurvivesApplicationFailure() throws Exception {
        authenticate("one");
        assertThrows(
                IOException.class,
                () ->
                        filter.doFilter(
                                request("/api/tasks/practice/sum/run", "{}"),
                                new MockHttpServletResponse(),
                                (req, res) -> {
                                    var sameUser = new MockHttpServletResponse();
                                    filter.doFilter(
                                            request("/api/lobbies/1/tasks/1/submission", "{}"),
                                            sameUser,
                                            (nestedReq, nestedRes) ->
                                                    fail("Concurrent work reached Runner"));
                                    assertEquals(429, sameUser.getStatus());
                                    authenticate("two");
                                    var other = new MockHttpServletResponse();
                                    filter.doFilter(
                                            request("/api/tasks/practice/sum/run", "{}"),
                                            other,
                                            (nestedReq, nestedRes) -> {});
                                    assertEquals(200, other.getStatus());
                                    authenticate("one");
                                    throw new IOException("Synthetic downstream failure");
                                }));
        var after = new MockHttpServletResponse();
        filter.doFilter(request("/api/tasks/practice/sum/run", "{}"), after, (req, res) -> {});
        assertEquals(200, after.getStatus());
    }

    @Test
    void leavesUnauthenticatedProtectedBodiesToSecurityAndMarksPrivateResponsesUncacheable()
            throws Exception {
        var called = new AtomicBoolean();
        var response = new MockHttpServletResponse();
        filter.doFilter(
                request("/api/tasks/practice/sum/run", "{}"),
                response,
                (req, res) -> called.set(true));
        assertTrue(called.get());
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test
    void rejectsAmbiguousLoginJsonAndUnsupportedEncoding() throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(
                request("/api/auth/login", "{\"email\":\"a\",\"email\":\"b\"}"),
                response,
                (req, res) -> fail("Duplicate JSON reached application"));
        assertEquals(400, response.getStatus());
        var compressed = request("/api/auth/login", "{}");
        compressed.addHeader("Content-Encoding", "gzip");
        response = new MockHttpServletResponse();
        filter.doFilter(
                compressed, response, (req, res) -> fail("Compressed request reached application"));
        assertEquals(415, response.getStatus());
    }

    private static MockHttpServletRequest request(String path, String content) {
        var request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/json");
        request.setContent(content.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private static void authenticate(String subject) {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new JwtAuthenticationToken(
                                Jwt.withTokenValue("synthetic-test-token")
                                        .header("alg", "HS256")
                                        .subject(subject)
                                        .build()));
    }
}
