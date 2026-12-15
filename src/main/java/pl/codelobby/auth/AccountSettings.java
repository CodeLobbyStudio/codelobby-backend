package pl.codelobby.auth;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.dto.RegisterResponse;
import pl.codelobby.common.error.ApiException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The person manages the account alone, as the GDPR expects: a new address (confirmed with a
 * link sent to it), a new password, a copy of all their data, and deleting the account. Changes
 * that could take the account over ask for the password, when the person has one.
 */
@Service
public class AccountSettings {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AccountEmails emails;
    private final AuthSessions sessions;
    private final AuthSessionRepository sessionRows;
    private final EmailTokenRepository tokens;
    private final UserIdentityRepository identities;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final SecureRandom random = new SecureRandom();

    public AccountSettings(UserRepository users, PasswordEncoder passwordEncoder, AccountEmails emails,
                           AuthSessions sessions, AuthSessionRepository sessionRows,
                           EmailTokenRepository tokens, UserIdentityRepository identities,
                           JdbcTemplate jdbc, JsonMapper json) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.emails = emails;
        this.sessions = sessions;
        this.sessionRows = sessionRows;
        this.tokens = tokens;
        this.identities = identities;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** A new address: a link goes to it, and the account changes once the link is opened. */
    @Transactional
    public RegisterResponse changeEmail(Long userId, String rawEmail, String password, String origin) {
        User user = activeUser(userId);
        checkPassword(user, password);
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (email.equals(user.getEmail())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMAIL_UNCHANGED", "This is the account's address already");
        }
        if (AccountEmails.undeliverable(email)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMAIL_NOT_DELIVERABLE", "This address cannot receive e-mail");
        }
        if (DisposableDomains.contains(email)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMAIL_DISPOSABLE", "Throwaway mailboxes cannot be used");
        }
        if (users.findByEmail(email).isPresent()) throw addressTaken();
        emails.sendEmailChange(user, email, origin);
        return new RegisterResponse(email, emails.resendAfterSeconds());
    }

    /** A new password, knowing the current one; every other device is signed out. */
    @Transactional
    public User changePassword(Long userId, String currentPassword, String newPassword) {
        User user = activeUser(userId);
        if (!user.hasPassword()) {
            throw new ApiException(HttpStatus.CONFLICT, "PASSWORD_NOT_SET",
                    "The account has no password yet; set one with a link by e-mail");
        }
        checkPassword(user, currentPassword);
        if (newPassword.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD", "Password is too long");
        }
        user.changePassword(passwordEncoder.encode(newPassword));
        sessions.revokeAll(userId);
        tokens.useAll(userId, Instant.now());
        return user;
    }

    /**
     * Deleting the account, for good: the address typed again (and the password, if there is
     * one) confirm it. Personal data goes; results in lobbies stay under "Usunięte konto".
     */
    @Transactional
    public void deleteAccount(Long userId, String confirmEmail, String password) {
        User user = activeUser(userId);
        if (confirmEmail == null || !confirmEmail.trim().equalsIgnoreCase(user.getEmail())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CONFIRMATION_MISMATCH",
                    "Type the account's e-mail address to confirm");
        }
        checkPassword(user, password);
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        user.anonymize(passwordEncoder.encode(Base64.getEncoder().encodeToString(secret)), Instant.now());
        users.saveAndFlush(user);
        // Unsaved code in lobbies is the person's alone; sessions and links end now, and a provider's
        // account no longer leads here (coming back with it makes a new account).
        jdbc.update("DELETE FROM lobby_task_drafts WHERE user_id = ?", userId);
        sessionRows.deleteForUser(userId);
        tokens.deleteForUser(userId);
        identities.deleteForUser(userId);
    }

    /** Everything the account holds, as JSON (the right of access and to data portability). */
    @Transactional(readOnly = true)
    public Map<String, Object> export(Long userId) {
        User user = activeUser(userId);
        var data = new LinkedHashMap<String, Object>();
        data.put("exportedAt", Instant.now().toString());
        var account = new LinkedHashMap<String, Object>();
        account.put("id", user.getId());
        account.put("email", user.getEmail());
        account.put("emailVerifiedAt", text(user.getEmailVerifiedAt()));
        account.put("createdAt", text(user.getCreatedAt()));
        account.put("termsVersion", user.getTermsVersion());
        account.put("termsAcceptedAt", text(user.getTermsAcceptedAt()));
        account.put("firstName", user.getFirstName());
        account.put("lastName", user.getLastName());
        account.put("hasPassword", user.hasPassword());
        if (user.getAcademicEmail() != null) {
            var academic = new LinkedHashMap<String, Object>();
            academic.put("email", user.getAcademicEmail());
            academic.put("institution", user.getAcademicInstitution());
            academic.put("student", user.isAcademicStudent());
            academic.put("studentNumber", user.getStudentNumber());
            academic.put("verifiedAt", text(user.getAcademicVerifiedAt()));
            account.put("university", academic);
        }
        data.put("account", account);
        data.put("signInProviders", jdbc.queryForList("""
                SELECT provider, subject, created_at AS "createdAt", last_used_at AS "lastUsedAt"
                FROM user_identities WHERE user_id = ? ORDER BY created_at""", userId));
        data.put("sessions", jdbc.queryForList("""
                SELECT device, created_at AS "createdAt", last_used_at AS "lastUsedAt", expires_at AS "expiresAt",
                       revoked_at AS "endedAt"
                FROM auth_sessions WHERE user_id = ? ORDER BY created_at DESC""", userId));
        data.put("lobbies", jdbc.queryForList("""
                SELECT l.id, l.name, m.role, m.joined_at AS "joinedAt", l.created_at AS "createdAt",
                       l.started_at AS "startedAt", l.ends_at AS "endsAt"
                FROM lobby_members m JOIN lobbies l ON l.id = m.lobby_id
                WHERE m.user_id = ? ORDER BY m.joined_at""", userId));
        data.put("submissions", withJson(jdbc.queryForList("""
                SELECT s.id, l.id AS "lobbyId", l.name AS "lobby", lt.title_snapshot AS "task",
                       s.submitted_at AS "submittedAt", s.files::text AS files,
                       s.public_evaluation::text AS evaluation
                FROM lobby_submissions s
                JOIN lobby_tasks lt ON lt.id = s.lobby_task_id
                JOIN lobbies l ON l.id = lt.lobby_id
                WHERE s.user_id = ? ORDER BY s.submitted_at""", userId), "files", "evaluation"));
        data.put("drafts", withJson(jdbc.queryForList("""
                SELECT l.id AS "lobbyId", l.name AS "lobby", lt.title_snapshot AS "task", d.files::text AS files
                FROM lobby_task_drafts d
                JOIN lobby_tasks lt ON lt.id = d.lobby_task_id
                JOIN lobbies l ON l.id = lt.lobby_id
                WHERE d.user_id = ?""", userId), "files"));
        // Deleted tasks too, as long as they are kept for the lobbies made with them.
        data.put("tasks", jdbc.queryForList("""
                SELECT id, title, description, type, difficulty, created_at AS "createdAt",
                       deleted_at AS "deletedAt"
                FROM tasks WHERE author_id = ? ORDER BY created_at""", userId));
        return data;
    }

    static ApiException addressTaken() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "Email is already registered");
    }

    private User activeUser(Long userId) {
        return users.findById(userId)
                .filter(user -> !user.isDeleted())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Invalid access token"));
    }

    /** With a password of the person's own, changes that matter ask for it (403, not 401: the session stays). */
    private void checkPassword(User user, String password) {
        if (!user.hasPassword()) return;
        if (password == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PASSWORD_INCORRECT", "The password is not correct");
        }
    }

    private List<Map<String, Object>> withJson(List<Map<String, Object>> rows, String... columns) {
        for (var row : rows) {
            for (String column : columns) {
                Object value = row.get(column);
                if (value instanceof String text) row.put(column, json.readTree(text));
            }
        }
        return rows;
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
