package pl.codelobby.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import pl.codelobby.auth.dto.EmailStartResponse;
import pl.codelobby.auth.dto.LoginRequest;
import pl.codelobby.auth.dto.RegisterRequest;
import pl.codelobby.auth.dto.RegisterResponse;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.common.error.RetryLaterException;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AcademicVerification academic;
    private final AccountEmails emails;
    private final Terms terms;
    private final SendLimits limits;
    private final UserIdentityRepository identities;
    private final TransactionTemplate transactions;

    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            AcademicVerification academic,
            AccountEmails emails,
            Terms terms,
            SendLimits limits,
            UserIdentityRepository identities,
            TransactionTemplate transactions
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.academic = academic;
        this.emails = emails;
        this.terms = terms;
        this.limits = limits;
        this.identities = identities;
        this.transactions = transactions;
    }

    /**
     * Registering with an e-mail and a password (or without one): the account works once the address
     * is confirmed with the code sent to it, on the page that registered it. Registering again on an
     * address nobody confirmed sends a new code with the new password (the code works only with that
     * page's ticket, and sets only that page's password: someone else's try, before or after, cannot
     * set theirs).
     */
    @Transactional
    public RegisterResponse register(RegisterRequest request, String network) {

        String email = request.email()
                .trim()
                .toLowerCase(Locale.ROOT);

        checkMailbox(email);

        boolean withPassword = request.password() != null;
        if (withPassword && request.password()
                .getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PASSWORD",
                    "Password is too long"
            );
        }

        // Slow, so before the account is locked: it may be confirmed at this very moment.
        String passwordHash = withPassword
                ? passwordEncoder.encode(request.password())
                : UnknownPassword.hash(passwordEncoder);
        takeFromNetwork(email, network);
        User existing = userRepository.lockByEmail(email).orElse(null);
        if (existing != null && existing.isEmailVerified()) {
            throw alreadyRegistered();
        }

        User user = existing != null ? existing : new User(email, passwordHash);
        // Signing in with an older password stops working: only the newest one may be confirmed.
        if (withPassword) user.changePassword(passwordHash);
        else user.dropPassword(passwordHash);
        if (existing == null) {
            try {
                user = userRepository.saveAndFlush(user);
            } catch (DataIntegrityViolationException exception) {
                throw alreadyRegistered();
            }
        }
        if (Boolean.TRUE.equals(request.acceptTerms())) terms.accept(user);
        String ticket = emails.sendSignUpCode(user, withPassword ? passwordHash : null, request.returnTo());

        return new RegisterResponse(user.getEmail(), emails.resendAfterSeconds(), ticket);
    }

    /** An address a new account may have: a real mailbox, and not a throwaway one. */
    private static void checkMailbox(String email) {
        if (AccountEmails.undeliverable(email)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "EMAIL_NOT_DELIVERABLE",
                    "This address cannot receive e-mail"
            );
        }

        if (DisposableDomains.contains(email)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "EMAIL_DISPOSABLE",
                    "Throwaway mailboxes cannot be used"
            );
        }
    }

    /**
     * The address typed on the first sign-in screen: what comes next. It says whether the address
     * has an account (as registering always did), so one network may ask only so often; over the
     * limit the page goes on to the password without knowing.
     */
    public EmailStartResponse.Next start(String rawEmail, String network) {
        limits.take(SendLimits.START_NETWORK, SendLimits.network(network)).ifPresent(refusal -> {
            throw tooManyRequests(refusal);
        });
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmail(email).filter(User::isEmailVerified).orElse(null);
        if (user != null) {
            return user.hasPassword() ? EmailStartResponse.Next.PASSWORD : EmailStartResponse.Next.NO_PASSWORD;
        }
        checkMailbox(email);
        return EmailStartResponse.Next.SIGN_UP;
    }

    /**
     * Signing in with a code instead of the password: gives the page's ticket for it. As with a new
     * password, an address without an account gets the same answer (and no e-mail).
     */
    @Transactional
    public String sendSignInCode(String rawEmail, String network) {
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        limits.take(SendLimits.CODE_NETWORK, SendLimits.network(network)).ifPresent(refusal -> {
            throw tooManyRequests(refusal);
        });
        takeFromNetwork(email, network);
        limits.take(SendLimits.CODE_ADDRESS, email).ifPresent(refusal -> {
            throw tooManyEmails(refusal);
        });
        return userRepository.findByEmail(email)
                .filter(User::isEmailVerified)
                .map(emails::sendSignInCode)
                .orElseGet(emails::emptyTicket);
    }

    /** "Wyślij ponownie" under the code; one address waits a minute between two (AccountEmails). */
    @Transactional
    public String sendCodeAgain(String ticket, String network) {
        limits.take(SendLimits.CODE_NETWORK, SendLimits.network(network)).ifPresent(refusal -> {
            throw tooManyRequests(refusal);
        });
        takeFromNetwork(emails.addressOf(ticket), network);
        return emails.sendCodeAgain(ticket);
    }

    /** One more code for this address from this network: whoever asks there has only so many a day. */
    private void takeFromNetwork(String email, String network) {
        limits.take(SendLimits.CODE_ADDRESS_NETWORK, email + "\n" + SendLimits.network(network)).ifPresent(refusal -> {
            throw tooManyEmails(refusal);
        });
    }

    private static RetryLaterException tooManyRequests(SendLimits.Refusal refusal) {
        return new RetryLaterException(
                "RATE_LIMIT_EXCEEDED",
                "Too many requests; wait before trying again",
                refusal.seconds()
        );
    }

    private static RetryLaterException tooManyEmails(SendLimits.Refusal refusal) {
        return refusal.full()
                ? new RetryLaterException("EMAIL_DAILY_LIMIT",
                        "Too many e-mails to this address today", refusal.seconds())
                : new RetryLaterException("EMAIL_SENT_RECENTLY",
                        "An e-mail was sent a moment ago", refusal.seconds());
    }

    private static ApiException alreadyRegistered() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "EMAIL_ALREADY_EXISTS",
                "Email is already registered"
        );
    }

    public User authenticate(LoginRequest request) {

        String email = request.email()
                .trim()
                .toLowerCase(Locale.ROOT);

        User user = userRepository.findByEmail(email)
                .orElseThrow(this::invalidCredentials);

        if (!passwordEncoder.matches(
                request.password(),
                user.getPasswordHash()
        ) || !user.hasPassword()) {
            throw invalidCredentials();
        }

        if (!user.isEmailVerified()) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "EMAIL_NOT_VERIFIED",
                    "Confirm the e-mail address with the code sent to it"
            );
        }

        return user;
    }

    /**
     * "Nie pamiętasz hasła?": a link to the address if it has an account. Limited per address (a
     * minute apart, ten a day) and per network address (thirty an hour), the same way whether or
     * not the address has an account: the answers never tell. A refusal says how long to wait.
     * returnTo: where the person was going, kept for after the new password.
     */
    @Transactional
    public void forgotPassword(String rawEmail, String origin, String returnTo, String network) {
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        limits.take(SendLimits.RESET_NETWORK, SendLimits.network(network)).ifPresent(refusal -> {
            throw tooManyRequests(refusal);
        });
        limits.take(SendLimits.RESET_ADDRESS, email).ifPresent(refusal -> {
            throw tooManyEmails(refusal);
        });
        userRepository.findByEmail(email).ifPresent(user -> emails.sendPasswordReset(user, origin, returnTo));
    }

    @Transactional
    public AccountEmails.Opened resetPassword(String token, String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PASSWORD",
                    "Password is too long"
            );
        }
        return emails.resetPassword(token, passwordEncoder.encode(password));
    }

    public User signInExternally(SignInMethod provider, ExternalIdentity identity) {
        return signInExternally(provider, identity, false);
    }

    /**
     * The account of the person a provider (Google, GitHub, Microsoft) says signed in. The provider's
     * own id decides, once it is known here: the address may have changed there since. The first time
     * it is the verified address: an existing account (also one registered with a password or another
     * provider), or a new one named as there. A new account gets a random password nobody knows, so
     * it signs in only with a provider.
     *
     * <p>acceptedTerms: the page the person came from said that going on accepts the terms. A new
     * account records it (an existing one keeps the version it accepted).
     */
    public User signInExternally(SignInMethod provider, ExternalIdentity identity, boolean acceptedTerms) {
        try {
            return transactions.execute(transaction -> externalAccount(provider, identity, acceptedTerms));
        } catch (DataIntegrityViolationException raced) {
            // Signed in twice at once: the other request made the account or stored the identity.
            // The database ended this transaction with it, so a new one finds what is there now.
            return transactions.execute(transaction -> externalAccount(provider, identity, acceptedTerms));
        }
    }

    private User externalAccount(SignInMethod provider, ExternalIdentity identity, boolean acceptedTerms) {
        String subject = identity.subject();
        if (subject == null || subject.isBlank()) {
            // Without the id everybody would look the same.
            throw new IllegalStateException("The provider did not say who signed in");
        }
        String email = identity.email()
                .trim()
                .toLowerCase(Locale.ROOT);
        Instant now = Instant.now();

        // Locked, so an account being deleted at this moment is seen as deleted, not written back.
        User user = identities.findUserId(provider, subject)
                .flatMap(userRepository::lockById)
                .filter(known -> !known.isDeleted())
                .orElse(null);
        if (user != null) {
            identities.use(provider, subject, now);
        } else {
            user = userRepository.lockByEmail(email).orElseGet(() -> {
                User created = new User(email, "");
                created.dropPassword(UnknownPassword.hash(passwordEncoder));
                created.nameFromProvider(identity.givenName(), identity.familyName());
                return userRepository.saveAndFlush(created);
            });
            storeIdentity(user, provider, subject, now);
            if (!user.isEmailVerified()) {
                // Nobody had confirmed the address: whoever registered it with a password may not be
                // its owner, so that password stops working (the owner can set one by e-mail).
                user.dropPassword(UnknownPassword.hash(passwordEncoder));
                user.verifyEmail(now);
                emails.forgetLinks(user);
            }
        }
        // The provider verified these addresses: a university one gives the university and number.
        var verified = new java.util.ArrayList<String>();
        verified.add(email);
        verified.addAll(identity.otherVerifiedEmails());
        academic.confirmVerified(user, verified);
        if (acceptedTerms && user.getTermsVersion() == null) terms.accept(user);
        return user;
    }

    /**
     * From now on this provider's account signs in here. An account that already has another one of
     * the same provider stays closed to it: the address belongs to somebody else there now.
     */
    private void storeIdentity(User user, SignInMethod provider, String subject, Instant now) {
        UserIdentity stored = identities.findByUser_IdAndProvider(user.getId(), provider).orElse(null);
        if (stored == null) {
            identities.saveAndFlush(new UserIdentity(user, provider, subject, now));
        } else if (!stored.getSubject().equals(subject)) {
            log.warn("Refused a sign-in with {}: another account there already signs in to the one with this address",
                    provider);
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "SIGN_IN_OTHER_ACCOUNT",
                    "The account with this address signs in with another account of this provider"
            );
        }
        // The same id: another tab stored it while this one waited for the account.
    }

    private ApiException invalidCredentials() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_CREDENTIALS",
                "Invalid email or password"
        );
    }
}
