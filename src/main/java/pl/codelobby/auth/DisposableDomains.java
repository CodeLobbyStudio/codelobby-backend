package pl.codelobby.auth;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Throwaway mailboxes (an address that works for minutes): the list in disposable-domains.txt. */
final class DisposableDomains {

    private static final Set<String> DOMAINS = load();

    private DisposableDomains() {
    }

    /** The address is in one of the listed domains or their subdomains. */
    static boolean contains(String email) {
        String domain = email.substring(email.lastIndexOf('@') + 1).trim().toLowerCase(Locale.ROOT);
        while (true) {
            if (DOMAINS.contains(domain)) return true;
            int dot = domain.indexOf('.');
            if (dot < 0 || domain.indexOf('.', dot + 1) < 0) return false;
            domain = domain.substring(dot + 1);
        }
    }

    private static Set<String> load() {
        try (var input = new ClassPathResource("disposable-domains.txt").getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .map(line -> line.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());
        } catch (IOException missing) {
            throw new UncheckedIOException("disposable-domains.txt is missing", missing);
        }
    }
}
