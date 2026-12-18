package pl.codelobby.auth.dto;

/** What the sign-in page shows after the address was typed. */
public record EmailStartResponse(Next next) {

    public enum Next {
        /** An account with a password: ask for it. */
        PASSWORD,
        /** An account without a password (made with Google, GitHub or a code): that way again. */
        NO_PASSWORD,
        /** No account, or one nobody confirmed: make it, with a password or without. */
        SIGN_UP
    }
}
