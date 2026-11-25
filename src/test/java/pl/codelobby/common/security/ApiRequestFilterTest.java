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
                long retryAfter = Long.parseLong(response.getHeader("Retry-After"));
                assertTrue(retryAfter >= 1 && retryAfter <= 60, "Retry-After " + retryAfter);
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

    /** Two groups of a school open and refresh the site, sign in and sign out within one minute, all from one address. */
    @Test
    void groupsBehindOneAddressRenewTheirSessionsWithoutUsingUpSigningIn() throws Exception {
        for (int i = 0; i < 600; i++) assertEquals(200, answerTo(i % 15 == 0 ? "/api/auth/logout" : "/api/auth/refresh"));
        assertEquals(429, answerTo("/api/auth/refresh"));
        assertEquals(200, answerTo("/api/auth/login"));
        assertEquals(200, answerTo("/api/auth/google/session"));
        // Another network has a count of its own.
        var elsewhere = request("/api/auth/refresh", "{}");
        elsewhere.setRemoteAddr("198.51.100.7");
        var response = new MockHttpServletResponse();
        filter.doFilter(elsewhere, response, (req, res) -> {});
        assertEquals(200, response.getStatus());
    }

    private int answerTo(String path) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request(path, "{}"), response, (req, res) -> {});
        return response.getStatus();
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
    void deletingIsLimitedLikeOtherChangesAndSpendsNoReads() throws Exception {
        authenticate("one");
        for (int i = 0; i < 61; i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(
                    new MockHttpServletRequest("DELETE", "/api/tasks/" + i), response, (req, res) -> {});
            assertEquals(i < 60 ? 200 : 429, response.getStatus());
        }
        var read = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/api/tasks/mine"), read, (req, res) -> {});
        assertEquals(200, read.getStatus());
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

    @Test
    void runsAreATokenBucketAndEveryRefusalSaysWhenToRetry() throws Exception {
        authenticate("runner");
        for (int i = 0; i < 6; i++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request("/api/lobbies/1/tasks/1/run", "{}"), response, (req, res) -> {});
            assertEquals(i < 5 ? 200 : 429, response.getStatus());
            if (i == 5) {
                assertEquals("3", response.getHeader("Retry-After"));
                assertTrue(response.getContentAsString().contains("RATE_LIMIT_EXCEEDED"));
            }
        }
        var read = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/api/lobbies/1"), read, (req, res) -> {});
        assertEquals(200, read.getStatus(), "Runs do not spend the read budget");
    }

    @Test
    void lobbyReadsRevalidateWhileOtherResponsesStayUncached() throws Exception {
        authenticate("one");
        for (String path : java.util.List.of("/api/lobbies", "/api/lobbies/4", "/api/lobbies/4/grades")) {
            var response = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", path), response, (req, res) -> {});
            assertEquals("no-cache, private", response.getHeader("Cache-Control"), path);
        }
        for (var request : java.util.List.of(new MockHttpServletRequest("GET", "/api/lobbies/4/events"),
                new MockHttpServletRequest("GET", "/api/tasks/2"), request("/api/lobbies/4/start", "{}"))) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> {});
            assertEquals("no-store", response.getHeader("Cache-Control"), request.getRequestURI());
        }
    }

    @Test
    void eventStreamsHoldTheirOwnPermitUntilTheStreamEndsNeverAReadPermit() throws Exception {
        authenticate("watcher");
        var open = new java.util.ArrayList<MockHttpServletRequest>();
        for (int i = 0; i < 4; i++) {
            var request = new MockHttpServletRequest("GET", "/api/lobbies/" + i + "/events");
            request.setAsyncSupported(true);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> req.startAsync());
            assertEquals(200, response.getStatus());
            open.add(request);
        }
        var fifth = new MockHttpServletRequest("GET", "/api/lobbies/9/events");
        fifth.setAsyncSupported(true);
        var refused = new MockHttpServletResponse();
        filter.doFilter(fifth, refused, (req, res) -> fail("A fifth stream reached the application"));
        assertEquals(429, refused.getStatus());
        assertNotNull(refused.getHeader("Retry-After"));
        // Eight concurrent reads still fit next to four open streams.
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        filter.doFilter(new MockHttpServletRequest("GET", "/api/lobbies/1"), new MockHttpServletResponse(),
                (req, res) -> reads.incrementAndGet());
        assertEquals(1, reads.get());
        // When a stream ends, its permit returns.
        ((org.springframework.mock.web.MockAsyncContext) open.getFirst().getAsyncContext()).complete();
        var again = new MockHttpServletRequest("GET", "/api/lobbies/9/events");
        again.setAsyncSupported(true);
        var reopened = new MockHttpServletResponse();
        filter.doFilter(again, reopened, (req, res) -> req.startAsync());
        assertEquals(200, reopened.getStatus());
    }

    private static MockHttpServletRequest request(String path, String content) {
        var request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/json");
        request.setContent(content.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test
    void boundsTaskUpdatesLikeTaskCreationButKeepsOtherPutsOnReadLimits() throws Exception {
        authenticate("one");
        var update =
                new MockHttpServletRequest("PUT", "/api/tasks/7") {
                    @Override
                    public long getContentLengthLong() {
                        return ApiRequestFilter.MAX_API_BYTES + 1L;
                    }
                };
        var rejected = new MockHttpServletResponse();
        filter.doFilter(
                update, rejected, (req, res) -> fail("Oversized task update reached application"));
        assertEquals(413, rejected.getStatus());

        var other = new MockHttpServletRequest("PUT", "/api/tasks/7/files");
        var reached = new AtomicBoolean();
        filter.doFilter(other, new MockHttpServletResponse(), (req, res) -> reached.set(true));
        assertTrue(reached.get());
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
