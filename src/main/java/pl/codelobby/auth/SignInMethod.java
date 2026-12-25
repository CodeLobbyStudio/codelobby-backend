package pl.codelobby.auth;

import java.util.Locale;

/** How a person signs in: with a password of their own or with a provider's account. */
public enum SignInMethod {
    PASSWORD, GOOGLE, GITHUB, MICROSOFT;

    /** The method of a provider named as in its addresses ("google"). */
    static SignInMethod ofProvider(String name) {
        return valueOf(name.toUpperCase(Locale.ROOT));
    }
}
