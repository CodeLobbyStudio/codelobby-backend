package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.common.error.RetryLaterException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * What goes out by e-mail to prove an address. Codes: six digits confirming it when signing up, or
 * signing in without the password; a code works only on the page that asked for it (which holds a
 * random ticket), once, for ten minutes and five tries. Links: a new password ("Nie pamiętasz
 * hasła?") and a new address; a link works once and for a limited time, and leads to the web app's
 * own address (one of the allowed origins). Only hashes are stored. Codes, links to a new password
 * and links to a new address are limited apart (a minute between two, and so many a day), so codes
 * a stranger asks for never stand in the way of a new password.
 */
@Service
public class AccountEmails {

    static final Duration VERIFY_TIME = Duration.ofHours(24);
    static final Duration RESET_TIME = Duration.ofHours(1);
    static final Duration CODE_TIME = Duration.ofMinutes(10);
    /** Tries of one code: with twenty codes a day, a guess hits at most once in 10 000 days. */
    static final int CODE_TRIES = 5;
    static final Duration RESEND_AFTER = Duration.ofSeconds(60);
    static final int DAILY_LIMIT = 10;
    static final int DAILY_CODES = SendLimits.CODE_ADDRESS.max();
    /** What confirms the account's own address: codes, and the links sent before there were codes. */
    private static final Set<EmailToken.Purpose> CODES =
            Set.of(EmailToken.Purpose.SIGN_UP, EmailToken.Purpose.SIGN_IN, EmailToken.Purpose.VERIFY);

    /** What a working link gives: the account, signed in, and where the person was going. */
    public record Opened(User user, String returnTo) {
    }

    private final EmailTokenRepository tokens;
    private final AccountMailer mailer;
    private final AcademicVerification academic;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final String contact;
    private final List<String> origins;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AccountEmails(
            EmailTokenRepository tokens,
            AccountMailer mailer,
            AcademicVerification academic,
            UserRepository users,
            PasswordEncoder passwords,
            @Value("${app.contact-email:codelobby.app@gmail.com}") String contact,
            @Value("${app.sign-in.origins:}") String origins
    ) {
        this(tokens, mailer, academic, users, passwords, contact, origins, Clock.systemUTC());
    }

    AccountEmails(EmailTokenRepository tokens, AccountMailer mailer, AcademicVerification academic,
                  UserRepository users, PasswordEncoder passwords, String contact, String origins, Clock clock) {
        this.tokens = tokens;
        this.mailer = mailer;
        this.academic = academic;
        this.users = users;
        this.passwords = passwords;
        this.contact = contact;
        this.origins = Arrays.stream(origins == null ? new String[0] : origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .sorted()
                .toList();
        this.clock = clock;
    }

    /**
     * Signing up: the code that confirms the address and sets the password chosen now (null: none).
     * Gives the ticket the page sends back with the code.
     */
    String sendSignUpCode(User user, String passwordHash, String returnTo) {
        String code = newCode();
        String ticket = issue(user, EmailToken.Purpose.SIGN_UP, passwordHash, returnTo, CODE_TIME, true, null, code);
        mailer.send(AccountMails.signUpCode(user.getEmail(), code));
        return ticket;
    }

    /** Signing in without the password: a code, and the page's ticket for it. */
    String sendSignInCode(User user) {
        String code = newCode();
        String ticket = issue(user, EmailToken.Purpose.SIGN_IN, null, null, CODE_TIME, true, null, code);
        mailer.send(AccountMails.signInCode(user.getEmail(), code));
        return ticket;
    }

    /**
     * Another code for the page that holds this ticket, also one whose code expired or was tried too
     * often: the same purpose, password and way back, and a new ticket. A page reloaded while the
     * person was reading their mail needs nothing but the ticket.
     */
    @Transactional
    public String sendCodeAgain(String ticket) {
        EmailToken asked = askedFor(ticket);
        return asked.getPurpose() == EmailToken.Purpose.SIGN_UP
                ? sendSignUpCode(asked.getUser(), asked.getPasswordHash(), asked.getReturnTo())
                : sendSignInCode(asked.getUser());
    }

    /** Where the code of this ticket went. */
    String addressOf(String ticket) {
        return askedFor(ticket).getUser().getEmail();
    }

    private EmailToken askedFor(String ticket) {
        return tokens.findByTokenHash(hash(ticket))
                .filter(token -> token.getCodeHash() != null && !token.isUsed())
                .orElseThrow(AccountEmails::codeEnded);
    }

    /** A ticket no code belongs to: for an address without an account the answer looks the same. */
    String emptyTicket() {
        return randomText();
    }

    /** "Nie pamiętasz hasła?": a link to set a new one; quietly nothing when the limit is reached. */
    void sendPasswordReset(User user, String origin, String returnTo) {
        String token = issue(user, EmailToken.Purpose.RESET, null, returnTo, RESET_TIME, false, null, null);
        if (token != null) {
            mailer.send(AccountMails.resetPassword(user.getEmail(), link(origin, "/reset-password", token)));
        }
    }

    /** Changing the address: the link goes to the new one; the account keeps the old until it is opened. */
    void sendEmailChange(User user, String newEmail, String origin) {
        String token = issue(user, EmailToken.Purpose.CHANGE, null, "/profile", VERIFY_TIME, true, newEmail, null);
        mailer.send(AccountMails.confirmEmailChange(newEmail, link(origin, "/verify-email", token)));
    }

    /**
     * The code typed on the page that asked for it: the address is the person's. Signing up, the
     * password chosen on that page becomes the account's. A wrong code counts as a try even though
     * the request fails.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Opened enterCode(String ticket, String code) {
        EmailToken asked = tokens.findByTokenHash(hash(ticket))
                .filter(token -> token.getCodeHash() != null && token.usableAt(clock.instant()))
                .orElseThrow(AccountEmails::codeEnded);
        // One at a time for the account: two codes entered at once would wait for each other's rows.
        users.lockById(asked.getUser().getId()).orElseThrow(AccountEmails::codeEnded);
        if (tokens.tryCode(asked.getId(), CODE_TRIES) == 0) throw codeEnded();
        if (!MessageDigest.isEqual(
                codeHash(ticket, code).getBytes(StandardCharsets.US_ASCII),
                asked.getCodeHash().getBytes(StandardCharsets.US_ASCII))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMAIL_CODE_WRONG", "The code is not correct");
        }
        return proven(asked);
    }

    /**
     * A link from an e-mail opened: confirming a new address (it becomes the account's; the old one
     * is told), or the one given when registering (links sent before there were codes).
     */
    @Transactional
    public Opened confirm(String token) {
        EmailToken link = usable(token, EmailToken.Purpose.VERIFY, EmailToken.Purpose.CHANGE);
        return link.getPurpose() == EmailToken.Purpose.CHANGE ? changeAddress(link) : proven(link);
    }

    /**
     * The account's own address is proven. The first time everything else sent before ends, and only
     * the password chosen on this very page counts: whoever registered the address in the meantime
     * may be someone else. Signing in later ends only the other codes, not a change of address the
     * person has just asked for.
     */
    private Opened proven(EmailToken sent) {
        User user = sent.getUser();
        Instant now = clock.instant();
        if (sent.getPasswordHash() != null) user.changePassword(sent.getPasswordHash());
        else if (sent.getPurpose() == EmailToken.Purpose.SIGN_UP) user.dropPassword(UnknownPassword.hash(passwords));
        user.verifyEmail(now);
        if (sent.getPurpose() == EmailToken.Purpose.SIGN_IN) tokens.useAll(user.getId(), CODES, now);
        else tokens.useAll(user.getId(), now);
        academic.confirmVerified(user, List.of(user.getEmail()));
        return new Opened(user, sent.getReturnTo());
    }

    private Opened changeAddress(EmailToken link) {
        User user = link.getUser();
        String old = user.getEmail();
        String address = link.getNewEmail();
        if (users.findByEmail(address).filter(other -> !other.getId().equals(user.getId())).isPresent()) {
            throw AccountSettings.addressTaken();
        }
        Instant now = clock.instant();
        user.changeEmail(address);
        user.verifyEmail(now);
        try {
            users.saveAndFlush(user);
        } catch (DataIntegrityViolationException raced) {
            throw AccountSettings.addressTaken();
        }
        tokens.useAll(user.getId(), now);
        academic.confirmVerified(user, List.of(address));
        mailer.send(AccountMails.emailChanged(old, address, contact));
        return new Opened(user, link.getReturnTo());
    }

    /** The password link opened with a new password; it also proves the address is the person's. */
    @Transactional
    public Opened resetPassword(String token, String passwordHash) {
        EmailToken link = usable(token, EmailToken.Purpose.RESET);
        User user = link.getUser();
        Instant now = clock.instant();
        user.changePassword(passwordHash);
        user.verifyEmail(now);
        tokens.useAll(user.getId(), now);
        academic.confirmVerified(user, List.of(user.getEmail()));
        return new Opened(user, link.getReturnTo());
    }

    /** Google or GitHub verified the address: links sent before stop working. */
    void forgetLinks(User user) {
        tokens.useAll(user.getId(), clock.instant());
    }

    long resendAfterSeconds() {
        return RESEND_AFTER.toSeconds();
    }

    private String issue(User user, EmailToken.Purpose purpose, String passwordHash, String returnTo,
                         Duration time, boolean refuseWhenLimited, String newEmail, String code) {
        // Requests sent at the same moment are counted one after another, not all as the first.
        users.lockById(user.getId());
        Instant now = clock.instant();
        Set<EmailToken.Purpose> sort = CODES.contains(purpose) ? CODES : Set.of(purpose);
        int daily = CODES.contains(purpose) ? DAILY_CODES : DAILY_LIMIT;
        Duration wait = tokens.lastSent(user.getId(), sort)
                .map(last -> Duration.between(now, last.plus(RESEND_AFTER)))
                .filter(Duration::isPositive)
                .orElse(Duration.ZERO);
        boolean tooMany = tokens.countSentSince(user.getId(), sort, now.minus(Duration.ofDays(1))) >= daily;
        if (tooMany || wait.isPositive()) {
            if (!refuseWhenLimited) return null;
            if (tooMany) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                        "EMAIL_DAILY_LIMIT", "Too many e-mails to this address today");
            }
            throw new RetryLaterException(
                    "EMAIL_SENT_RECENTLY", "An e-mail was sent a moment ago", wait.toSeconds() + 1);
        }
        String token = randomText();
        tokens.save(new EmailToken(user, purpose, hash(token), passwordHash, OAuthSignIn.returnPath(returnTo),
                now, now.plus(time)).withNewEmail(newEmail).withCode(code == null ? null : codeHash(token, code)));
        return token;
    }

    private String randomText() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String newCode() {
        return "%06d".formatted(random.nextInt(1_000_000));
    }

    /** The code with the ticket, which is not stored: the database alone does not give the code away. */
    private static String codeHash(String ticket, String code) {
        return hash(ticket + "\n" + code);
    }

    private EmailToken usable(String token, EmailToken.Purpose... purposes) {
        if (token == null || token.length() > 128) throw invalidLink();
        var allowed = Set.of(purposes);
        return tokens.findByTokenHash(hash(token.trim()))
                .filter(link -> allowed.contains(link.getPurpose()) && link.usableAt(clock.instant()))
                .orElseThrow(AccountEmails::invalidLink);
    }

    private String link(String origin, String path, String token) {
        String base = origin != null && origins.contains(origin) ? origin : origins.stream().findFirst().orElse("");
        return UriComponentsBuilder.fromUriString(base + path).queryParam("token", token).build().toUriString();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ApiException codeEnded() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "EMAIL_CODE_ENDED",
                "The code has expired, was used or tried too many times"
        );
    }

    private static ApiException invalidLink() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "EMAIL_LINK_INVALID",
                "The link has expired or was already used"
        );
    }

    /** Addresses no mailbox can have (reserved names): nobody could confirm them. */
    static boolean undeliverable(String email) {
        String domain = email.substring(email.lastIndexOf('@') + 1);
        Set<String> reserved = Set.of("example.com", "example.net", "example.org", "localhost");
        return reserved.contains(domain)
                || Set.of(".test", ".example", ".invalid", ".localhost", ".local").stream().anyMatch(domain::endsWith)
                || !domain.contains(".");
    }
}
