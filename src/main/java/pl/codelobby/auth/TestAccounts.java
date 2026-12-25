package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test accounts for trying CodeLobby out (a host and participants), made by whoever runs the
 * server, never by registering: they are in the reserved domain lobby.test, which no mailbox
 * has, and count as confirmed. Run once and exit, beside the running server:
 *
 * <pre>
 * java -jar codelobby-backend.jar --spring.main.web-application-type=none --app.test-accounts.create=10
 * java -jar codelobby-backend.jar --spring.main.web-application-type=none --app.test-accounts.add=5
 * java -jar codelobby-backend.jar --spring.main.web-application-type=none --app.test-accounts.disable=true
 * </pre>
 *
 * Creating prints each e-mail with a new password (an existing test account gets a new one);
 * adding makes that many more, numbered on, and leaves those there are with the passwords they have;
 * disabling gives them all passwords nobody knows, keeping what they did (lobbies, results).
 */
@Component
public class TestAccounts implements ApplicationRunner {

    static final String DOMAIN = "lobby.test";
    public static final String HOST = "prowadzacy@" + DOMAIN;
    private static final Pattern PARTICIPANT = Pattern.compile("uczestnik(\\d{2})@" + Pattern.quote(DOMAIN));
    private static final String LETTERS = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** One test account and its new password. */
    public record Account(String email, String name, String password) {
    }

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final ConfigurableApplicationContext context;
    private final int create;
    private final int add;
    private final boolean disable;
    private final SecureRandom random = new SecureRandom();

    public TestAccounts(
            UserRepository users,
            PasswordEncoder passwordEncoder,
            ConfigurableApplicationContext context,
            @Value("${app.test-accounts.create:0}") int create,
            @Value("${app.test-accounts.add:0}") int add,
            @Value("${app.test-accounts.disable:false}") boolean disable
    ) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.context = context;
        this.create = create;
        this.add = add;
        this.disable = disable;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (create <= 0 && add <= 0 && !disable) return;
        PrintStream out = System.out;
        List<Account> accounts = new ArrayList<>();
        if (create > 0) accounts.addAll(create(create));
        if (add > 0) accounts.addAll(add(add));
        if (!accounts.isEmpty()) {
            out.println();
            out.println("Konta testowe CodeLobby (domena " + DOMAIN + ", już potwierdzone):");
            out.println();
            out.printf("%-28s %-24s %s%n", "e-mail", "imię i nazwisko", "hasło");
            for (Account account : accounts) {
                out.printf("%-28s %-24s %s%n", account.email(), account.name(), account.password());
            }
            out.println();
        }
        if (disable) {
            out.println("Wyłączone konta testowe (hasła nieznane nikomu): " + disable());
        }
        System.exit(SpringApplication.exit(context, () -> 0));
    }

    /** A host and the given number of participants (at most 99), each with a new password. */
    public List<Account> create(int participants) {
        int count = Math.min(Math.max(participants, 1), 99);
        List<Account> accounts = new ArrayList<>();
        accounts.add(account(HOST, "Prowadzący", "Testowy"));
        for (int number = 1; number <= count; number++) accounts.add(participantAccount(number));
        return accounts;
    }

    /** That many more participants after the last there is (at most 99 in all); nobody else's password changes. */
    public List<Account> add(int more) {
        int last = users.findByEmailEndingWith("@" + DOMAIN).stream()
                .map(user -> PARTICIPANT.matcher(user.getEmail()))
                .filter(Matcher::matches)
                .mapToInt(numbered -> Integer.parseInt(numbered.group(1)))
                .max()
                .orElse(0);
        List<Account> accounts = new ArrayList<>();
        for (int number = last + 1; number <= Math.min(last + more, 99); number++) accounts.add(participantAccount(number));
        return accounts;
    }

    private Account participantAccount(int number) {
        return account(participant(number), "Uczestnik", String.format("%02d", number));
    }

    /** The address of a participant's test account, by its number. */
    public static String participant(int number) {
        return String.format("uczestnik%02d@%s", number, DOMAIN);
    }

    /** Every test account gets a password nobody knows; returns how many. */
    public int disable() {
        List<User> accounts = users.findByEmailEndingWith("@" + DOMAIN);
        for (User user : accounts) {
            user.dropPassword(passwordEncoder.encode(password() + password()));
            users.saveAndFlush(user);
        }
        return accounts.size();
    }

    private Account account(String email, String firstName, String lastName) {
        String password = password();
        User user = users.findByEmail(email).orElseGet(() -> new User(email, ""));
        user.changePassword(passwordEncoder.encode(password));
        user.verifyEmail(Instant.now());
        if (user.getFirstName() == null || user.getLastName() == null) {
            user.updateProfile(firstName, lastName);
        }
        users.saveAndFlush(user);
        return new Account(email, user.getFirstName() + " " + user.getLastName(), password);
    }

    /** Like m9Mx-CLzn-VeDM: easy to read out and type, about 70 bits. */
    private String password() {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < 12; index++) {
            if (index > 0 && index % 4 == 0) text.append('-');
            text.append(LETTERS.charAt(random.nextInt(LETTERS.length())));
        }
        return text.toString();
    }
}
