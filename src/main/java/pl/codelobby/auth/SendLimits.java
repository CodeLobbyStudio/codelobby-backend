package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Limits on asking for e-mails, per e-mail address and per network address. They live in the
 * database, so a restart, a refreshed page, another tab or a direct request to the API changes
 * nothing; and each one is taken in a single statement, so requests sent at the same moment
 * cannot all slip through. Keys are HMACs with a key from the server's secret: no address, mail
 * or network, is stored.
 *
 * They never look at accounts: an address with an account and one without get the same answers,
 * so the limits tell nobody which addresses are registered. The last rule is for a question that
 * does tell (what comes after the address): it keeps lists of addresses from being tried out.
 */
@Component
public class SendLimits {

    /** At most {@code max} in a {@code window}, and {@code cooldown} apart (zero: only the window). */
    public record Rule(String name, Duration cooldown, Duration window, int max) {
    }

    /** Why a request waits, and how long. {@code full}: the window's count, not the cooldown. */
    public record Refusal(Duration delay, boolean full) {
        /** Whole seconds, at least one, for the Retry-After header. */
        public long seconds() {
            return Math.max(1, (delay.toMillis() + 999) / 1000);
        }
    }

    /** "Nie pamiętasz hasła?" for one address: a minute apart, ten a day. */
    public static final Rule RESET_ADDRESS =
            new Rule("reset-address", Duration.ofSeconds(60), Duration.ofDays(1), 10);
    /** The same from one network address, whatever addresses it asks for: thirty an hour. */
    public static final Rule RESET_NETWORK =
            new Rule("reset-network", Duration.ZERO, Duration.ofHours(1), 30);
    /** A code for one address, whoever asks: a minute apart, twenty a day. */
    public static final Rule CODE_ADDRESS =
            new Rule("code-address", Duration.ofSeconds(60), Duration.ofDays(1), 20);
    /** Of those, from one network: one stranger cannot use up the codes of an account's owner. */
    public static final Rule CODE_ADDRESS_NETWORK =
            new Rule("code-address-network", Duration.ZERO, Duration.ofDays(1), 8);
    /** The same from one network address: a whole class may sign in this way at once. */
    public static final Rule CODE_NETWORK =
            new Rule("code-network", Duration.ZERO, Duration.ofHours(1), 120);
    /** Addresses typed on the first sign-in screen, from one network (a school behind one address). */
    public static final Rule START_NETWORK =
            new Rule("start-network", Duration.ZERO, Duration.ofHours(1), 600);

    /*
     * Insert the first request of a key, or count one more when the cooldown has passed and the
     * window has room (a window that ended starts again). The row is locked while this runs, so a
     * second request at the same moment sees the first one's result. A row back: allowed.
     */
    private static final String TAKE = """
            INSERT INTO send_limits (key_hash, last_at, window_started_at, count_in_window)
            VALUES (?, ?, ?, 1)
            ON CONFLICT (key_hash) DO UPDATE SET
                last_at = EXCLUDED.last_at,
                window_started_at = CASE WHEN send_limits.window_started_at <= ?
                    THEN EXCLUDED.last_at ELSE send_limits.window_started_at END,
                count_in_window = CASE WHEN send_limits.window_started_at <= ?
                    THEN 1 ELSE send_limits.count_in_window + 1 END
            WHERE send_limits.last_at <= ?
              AND (send_limits.window_started_at <= ? OR send_limits.count_in_window < ?)
            RETURNING key_hash
            """;

    private final JdbcTemplate jdbc;
    private final byte[] secret;
    private final Clock clock;

    @Autowired
    public SendLimits(JdbcTemplate jdbc, @Value("${app.jwt.secret-base64}") String secretBase64) {
        this(jdbc, Base64.getDecoder().decode(secretBase64.trim()), Clock.systemUTC());
    }

    SendLimits(JdbcTemplate jdbc, byte[] secret, Clock clock) {
        this.jdbc = jdbc;
        this.secret = secret.clone();
        this.clock = clock;
    }

    /**
     * The network a request came from: an IPv4 address, or the first half of an IPv6 one (a home or
     * a server gets all addresses of the other half, so each of them is not someone else).
     */
    static String network(String address) {
        if (address == null || address.indexOf(':') < 0) return String.valueOf(address);
        try {
            int zone = address.indexOf('%');
            byte[] bytes = InetAddress.getByName(zone < 0 ? address : address.substring(0, zone)).getAddress();
            return bytes.length == 16 ? HexFormat.of().formatHex(bytes, 0, 8) + "/64" : address;
        } catch (UnknownHostException notAnAddress) {
            return address;
        }
    }

    /** Counts this request for {@code subject} under the rule; empty when it may go on. */
    public Optional<Refusal> take(Rule rule, String subject) {
        Instant now = clock.instant();
        String key = key(rule, subject);
        OffsetDateTime at = utc(now);
        OffsetDateTime windowOver = utc(now.minus(rule.window()));
        OffsetDateTime cooled = utc(now.minus(rule.cooldown()));
        var taken = jdbc.queryForList(TAKE, String.class,
                key, at, at, windowOver, windowOver, cooled, windowOver, rule.max());
        return taken.isEmpty() ? Optional.of(refusal(rule, key, now)) : Optional.empty();
    }

    /** Housekeeping: keys untouched since before {@code before} (their windows ended) go. */
    public int forgetBefore(Instant before) {
        return jdbc.update("DELETE FROM send_limits WHERE last_at < ? AND window_started_at < ?",
                utc(before), utc(before));
    }

    private Refusal refusal(Rule rule, String key, Instant now) {
        return jdbc.query("SELECT last_at, window_started_at, count_in_window FROM send_limits WHERE key_hash = ?",
                rows -> {
                    if (!rows.next()) return new Refusal(Duration.ofSeconds(1), false);
                    Instant last = rows.getObject(1, OffsetDateTime.class).toInstant();
                    Instant started = rows.getObject(2, OffsetDateTime.class).toInstant();
                    int count = rows.getInt(3);
                    Duration cooldown = Duration.between(now, last.plus(rule.cooldown()));
                    Instant windowEnds = started.plus(rule.window());
                    if (count >= rule.max() && windowEnds.isAfter(now)) {
                        Duration window = Duration.between(now, windowEnds);
                        return new Refusal(window.compareTo(cooldown) > 0 ? window : cooldown, true);
                    }
                    return new Refusal(cooldown, false);
                }, key);
    }

    private String key(Rule rule, String subject) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] digest = mac.doFinal(("send-limits\n" + rule.name() + "\n" + subject)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HmacSHA256 is unavailable", unavailable);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
