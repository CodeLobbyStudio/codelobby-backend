package pl.codelobby.auth;

import org.springframework.security.crypto.password.PasswordEncoder;

import java.security.SecureRandom;
import java.util.Base64;

/** The hash of a password nobody knows: the account signs in another way. */
final class UnknownPassword {

    private static final SecureRandom RANDOM = new SecureRandom();

    private UnknownPassword() {
    }

    static String hash(PasswordEncoder encoder) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return encoder.encode(Base64.getEncoder().encodeToString(secret));
    }
}
