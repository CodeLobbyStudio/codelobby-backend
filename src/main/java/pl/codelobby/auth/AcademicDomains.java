package pl.codelobby.auth;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Which e-mail addresses belong to a university: the domains of Polish universities (the USOS
 * API installations and the big ones outside USOS) with their subdomains, and any other .edu.pl
 * domain. A subdomain starting with "stud" (student.pwr.edu.pl, stud.prz.edu.pl) marks a
 * student's address, and so does a local part that is the student number (123456@…, or s123456@…
 * as at Politechnika Gdańska); anything else may be a student's or the staff's.
 */
@Component
public class AcademicDomains {

    /**
     * A university address: the university's name (null for an unlisted .edu.pl), whether it is a
     * student's, and the student number when the address is made of it (null otherwise).
     */
    public record Academic(String domain, String institution, boolean student, String studentNumber) {
    }

    private static final java.util.regex.Pattern STUDENT_NUMBER = java.util.regex.Pattern.compile("s?(\\d{5,8})");

    private final Map<String, String> institutions;

    public AcademicDomains() {
        this(load());
    }

    AcademicDomains(Map<String, String> institutions) {
        this.institutions = Map.copyOf(institutions);
    }

    public Optional<Academic> of(String email) {
        if (email == null) return Optional.empty();
        int at = email.lastIndexOf('@');
        if (at <= 0 || at == email.length() - 1) return Optional.empty();
        String domain = email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        var number = STUDENT_NUMBER.matcher(email.substring(0, at).trim().toLowerCase(Locale.ROOT));
        String studentNumber = number.matches() ? number.group(1) : null;
        if (!domain.matches("[a-z0-9.-]+") || domain.startsWith(".") || domain.contains("..")) {
            return Optional.empty();
        }
        // The university: the domain itself or the closest listed one it belongs to.
        String candidate = domain;
        while (true) {
            String institution = institutions.get(candidate);
            if (institution != null) {
                boolean student = studentNumber != null || student(domain, candidate);
                return Optional.of(new Academic(domain, institution, student, studentNumber));
            }
            int dot = candidate.indexOf('.');
            if (dot < 0 || candidate.indexOf('.', dot + 1) < 0) break;
            candidate = candidate.substring(dot + 1);
        }
        if (domain.endsWith(".edu.pl") && domain.split("\\.").length >= 3) {
            boolean student = studentNumber != null || domain.startsWith("stud");
            return Optional.of(new Academic(domain, null, student, studentNumber));
        }
        return Optional.empty();
    }

    /** student.pwr.edu.pl, stud.prz.edu.pl, students.mimuw.edu.pl: a label before the university starting with "stud". */
    private static boolean student(String domain, String university) {
        String before = domain.length() > university.length()
                ? domain.substring(0, domain.length() - university.length() - 1)
                : "";
        for (String label : before.split("\\.")) {
            if (label.startsWith("stud")) return true;
        }
        return false;
    }

    private static Map<String, String> load() {
        var map = new HashMap<String, String>();
        try (var input = new ClassPathResource("academic-domains.tsv").getInputStream()) {
            for (String line : new String(input.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", 2);
                if (parts.length == 2) map.put(parts[0].trim().toLowerCase(Locale.ROOT), parts[1].trim());
            }
        } catch (IOException missing) {
            throw new UncheckedIOException("academic-domains.tsv is missing", missing);
        }
        return map;
    }
}
