package pl.codelobby.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Signing in with a provider (Google, GitHub) the way web apps with a server do: OAuth 2.0
 * authorization code with PKCE. The browser goes to the provider in the same tab and comes back
 * to this server, which checks the state, trades the code (with the client secret), learns who
 * signed in and hands the page a one-minute, one-time code for its own session token. No
 * provider token ever reaches the browser.
 */
@Service
public class OAuthSignIn {

    private static final Logger log = LoggerFactory.getLogger(OAuthSignIn.class);

    static final String RETURN_PATH = "/login/";
    private static final Duration SIGN_IN_TIME = Duration.ofMinutes(10);
    private static final Duration CODE_TIME = Duration.ofMinutes(1);
    /** At most this many sign-ins wait for a provider at once; more are refused, not stored. */
    private static final int MAX_STARTED = 10_000;

    private final List<SignInProvider> providers;
    private final AuthService authService;
    private final UserRepository users;
    private final Set<String> origins;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Started> started = new ConcurrentHashMap<>();
    private final Map<String, Granted> granted = new ConcurrentHashMap<>();

    @Autowired
    public OAuthSignIn(
            List<SignInProvider> providers,
            AuthService authService,
            UserRepository users,
            @Value("${app.sign-in.origins:}") String origins
    ) {
        this(providers, authService, users, origins, Clock.systemUTC());
    }

    OAuthSignIn(
            List<SignInProvider> providers,
            AuthService authService,
            UserRepository users,
            String origins,
            Clock clock
    ) {
        this.providers = List.copyOf(providers);
        this.authService = authService;
        this.users = users;
        this.origins = Arrays.stream(origins == null ? new String[0] : origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.clock = clock;
    }

    /** A sign-in waiting for the provider: what it must come back with, and where to. */
    private record Started(String provider, String verifier, String nonce, String origin, String returnTo,
                           boolean acceptedTerms, Instant at) {
    }

    /** A finished sign-in waiting for the page to collect its session. */
    private record Granted(String provider, long userId, Instant at) {
    }

    /** Where to send the browser, and the state the browser must keep (in a cookie) until it is back. */
    public record Redirect(URI location, String state) {
    }

    /** Where the provider sends the browser back: /api/auth/{provider}/callback on the page's address. */
    static String callbackPath(String provider) {
        return "/api/auth/" + provider + "/callback";
    }

    public Redirect start(String providerName, String origin, String returnTo) {
        return start(providerName, origin, returnTo, false);
    }

    /** acceptedTerms: the page said that going on accepts the terms (a new account accepts them). */
    public Redirect start(String providerName, String origin, String returnTo, boolean acceptedTerms) {
        SignInProvider provider = provider(providerName);
        if (origin == null || !origins.contains(origin)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "SIGN_IN_ORIGIN_NOT_ALLOWED",
                    "Signing in is not allowed from this address"
            );
        }
        forgetExpired();
        if (started.size() >= MAX_STARTED) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMITED",
                    "Too many sign-ins at once; try again in a moment"
            );
        }
        String state = randomText();
        String codeVerifier = randomText();
        String nonce = randomText();
        started.put(state, new Started(
                provider.name(), codeVerifier, nonce, origin, returnPath(returnTo), acceptedTerms, clock.instant()));
        URI location = provider.authorizeUrl(
                origin + callbackPath(provider.name()), state, nonce, challenge(codeVerifier));
        return new Redirect(location, state);
    }

    /**
     * The provider sent the browser back: where to send it now. Success goes to the page that
     * collects the session with a one-time code; anything else back to the sign-in page with a
     * reason.
     */
    public URI callback(String providerName, String state, String cookieState, String code, String error) {
        Started sign = state == null ? null : started.remove(state);
        if (sign == null || !sign.provider().equals(providerName)
                || sign.at().plus(SIGN_IN_TIME).isBefore(clock.instant())) {
            return failure(sign == null ? fallbackOrigin() : sign.origin(), providerName, "expired", null);
        }
        // The state must come back in the same browser that started: no signing someone else in.
        if (!state.equals(cookieState)) {
            return failure(sign.origin(), providerName, "failed", sign.returnTo());
        }
        if (error != null || code == null || code.isBlank()) {
            return failure(sign.origin(), providerName,
                    "access_denied".equals(error) ? "cancelled" : "failed", sign.returnTo());
        }
        User user;
        try {
            ExternalIdentity identity = provider(providerName).identity(
                    code, sign.verifier(), sign.origin() + callbackPath(providerName), sign.nonce());
            user = authService.signInExternally(
                    SignInMethod.ofProvider(providerName), identity, sign.acceptedTerms());
        } catch (ApiException rejected) {
            return failure(sign.origin(), providerName, reason(rejected), sign.returnTo());
        } catch (RuntimeException unavailable) {
            // The person only sees that it failed; why (the provider, our keys) is for whoever runs the site.
            log.warn("Sign-in with {} failed", providerName, unavailable);
            return failure(sign.origin(), providerName, "failed", sign.returnTo());
        }
        String once = randomText();
        granted.put(once, new Granted(providerName, user.getId(), clock.instant()));
        var back = UriComponentsBuilder.fromUriString(sign.origin() + RETURN_PATH + providerName)
                .queryParam("code", once);
        if (sign.returnTo() != null) back.queryParam("returnTo", sign.returnTo());
        return back.encode().build().toUri();
    }

    /** Why a sign-in was refused, for the sign-in page (its "error" parameter). */
    private static String reason(ApiException rejected) {
        return switch (rejected.getCode()) {
            case "SIGN_IN_EMAIL_NOT_VERIFIED" -> "email";
            case "SIGN_IN_OTHER_ACCOUNT" -> "other-account";
            default -> "failed";
        };
    }

    /** The account of a finished sign-in, for its one-time code; the code is used up. */
    public User session(String providerName, String code) {
        Granted grant = code == null ? null : granted.remove(code);
        if (grant == null || !grant.provider().equals(providerName)
                || grant.at().plus(CODE_TIME).isBefore(clock.instant())) {
            throw expiredCode();
        }
        return users.findById(grant.userId()).orElseThrow(OAuthSignIn::expiredCode);
    }

    private SignInProvider provider(String name) {
        SignInProvider provider = providers.stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst()
                .orElse(null);
        if (provider == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SIGN_IN_PROVIDER_UNKNOWN", "Unknown sign-in provider");
        }
        if (!provider.enabled()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "SIGN_IN_PROVIDER_DISABLED",
                    "Signing in with this provider is not configured"
            );
        }
        return provider;
    }

    private static ApiException expiredCode() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "SIGN_IN_CODE_INVALID",
                "The sign-in has expired; sign in again"
        );
    }

    private URI failure(String origin, String provider, String reason, String returnTo) {
        var back = UriComponentsBuilder.fromUriString(origin + "/login")
                .queryParam("provider", provider)
                .queryParam("error", reason);
        if (returnTo != null) back.queryParam("returnTo", returnTo);
        return back.encode().build().toUri();
    }

    private String fallbackOrigin() {
        return origins.stream().sorted().findFirst().orElse("");
    }

    private void forgetExpired() {
        Instant now = clock.instant();
        started.values().removeIf(sign -> sign.at().plus(SIGN_IN_TIME).isBefore(now));
        granted.values().removeIf(grant -> grant.at().plus(CODE_TIME).isBefore(now));
    }

    /** A path in this app to go back to after signing in; nothing else (no other sites). */
    static String returnPath(String path) {
        if (path == null || path.length() > 512 || !path.startsWith("/") || path.startsWith("//")
                || path.contains("\\") || path.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return path;
    }

    private String randomText() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String codeVerifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
