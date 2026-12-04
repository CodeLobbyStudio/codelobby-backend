package pl.codelobby.auth;

import org.springframework.web.util.HtmlUtils;

/**
 * The account e-mails, in Polish: plain text and HTML built like e-mail needs it (tables,
 * inline styles, a button that works in Outlook too), with a preview line for the inbox. A code
 * stands in the subject too: it can be read from the notification, without opening the e-mail.
 */
final class AccountMails {

    private static final String TAGLINE = "CodeLobby · wspólne sesje programowania w Javie";

    /** The logo (the site's icon and "CodeLobby" in Inter), sent inside the e-mail under this Content-ID. */
    static final String LOGO_ID = "codelobby-logo";
    static final String LOGO = "mail/codelobby-logo.png";

    private AccountMails() {
    }

    /** What one e-mail says; lead is for HTML (above the button or the code), textLead for plain text (above the link or the code). */
    private record Copy(String subject, String preheader, String heading, String lead, String textLead,
                        String button, String note, boolean copyableLink) {

        Copy(String subject, String preheader, String heading, String lead, String textLead,
             String button, String note) {
            this(subject, preheader, heading, lead, textLead, button, note, true);
        }
    }

    static AccountMailer.Mail signUpCode(String to, String code) {
        return codeMail(to, code, new Copy(
                code + " to Twój kod do CodeLobby",
                "Wpisz go na stronie, na której zakładasz konto.",
                "Potwierdź swój adres e-mail",
                "Wpisz ten kod na stronie, na której zakładasz konto w CodeLobby:",
                "Wpisz ten kod na stronie, na której zakładasz konto w CodeLobby:",
                null,
                "Kod jest ważny przez 10 minut. Nikomu go nie podawaj. Jeśli to nie Ty zakładasz konto, po prostu zignoruj tę wiadomość.",
                false
        ));
    }

    static AccountMailer.Mail signInCode(String to, String code) {
        return codeMail(to, code, new Copy(
                code + " to Twój kod do CodeLobby",
                "Wpisz go na stronie logowania.",
                "Zaloguj się do CodeLobby",
                "Wpisz ten kod na stronie logowania:",
                "Wpisz ten kod na stronie logowania:",
                null,
                "Kod jest ważny przez 10 minut. Nikomu go nie podawaj. Jeśli to nie Ty się logujesz, zignoruj tę wiadomość: bez kodu nikt nie wejdzie na Twoje konto.",
                false
        ));
    }

    static AccountMailer.Mail resetPassword(String to, String link) {
        return mail(to, link, new Copy(
                "Ustaw nowe hasło do CodeLobby",
                "Link do zmiany hasła jest ważny przez godzinę.",
                "Ustaw nowe hasło",
                "Otrzymaliśmy prośbę o zmianę hasła do Twojego konta w CodeLobby. Kliknij przycisk poniżej, żeby ustawić nowe hasło.",
                "Otrzymaliśmy prośbę o zmianę hasła do Twojego konta w CodeLobby. Otwórz ten link, żeby ustawić nowe hasło:",
                "Ustaw nowe hasło",
                "Link jest ważny przez godzinę i działa tylko raz. Jeśli to nie Ty prosisz o zmianę hasła, zignoruj tę wiadomość. Twoje obecne hasło pozostanie bez zmian."
        ));
    }

    static AccountMailer.Mail confirmEmailChange(String to, String link) {
        return mail(to, link, new Copy(
                "Potwierdź nowy adres e-mail w CodeLobby",
                "Kliknij, żeby to był nowy adres Twojego konta.",
                "Potwierdź nowy adres e-mail",
                "Ten adres ma się stać adresem Twojego konta w CodeLobby. Kliknij przycisk poniżej, żeby potwierdzić zmianę. Do tego czasu konto zostaje przy poprzednim adresie.",
                "Ten adres ma się stać adresem Twojego konta w CodeLobby. Otwórz ten link, żeby potwierdzić zmianę (do tego czasu konto zostaje przy poprzednim adresie):",
                "Potwierdź nowy adres",
                "Link jest ważny przez 24 godziny. Jeśli to nie Ty zmieniasz adres, zignoruj tę wiadomość: nic się nie zmieni."
        ));
    }

    /** To the old address, once the new one is confirmed. */
    static AccountMailer.Mail emailChanged(String to, String newEmail, String contact) {
        return mail(to, "mailto:" + contact, new Copy(
                "Adres e-mail konta CodeLobby został zmieniony",
                "Konto używa teraz innego adresu.",
                "Adres e-mail został zmieniony",
                "Twoje konto w CodeLobby używa teraz adresu " + newEmail + ". Tego adresu używasz od teraz do logowania.",
                "Twoje konto w CodeLobby używa teraz adresu " + newEmail + ". Tego adresu używasz od teraz do logowania.",
                "Napisz do nas",
                "Jeśli to nie była Twoja zmiana, odpisz na tę wiadomość albo napisz na " + contact + ": przywrócimy konto.",
                false
        ));
    }

    private static AccountMailer.Mail mail(String to, String link, Copy copy) {
        String url = HtmlUtils.htmlEscape(link);
        return new AccountMailer.Mail(to, copy.subject(), text(copy, copy.copyableLink() ? link : null),
                html(copy, button(url, HtmlUtils.htmlEscape(copy.button())), copy.copyableLink() ? fallback(url) : ""),
                link);
    }

    private static AccountMailer.Mail codeMail(String to, String code, Copy copy) {
        return new AccountMailer.Mail(to, copy.subject(), text(copy, code), html(copy, digits(code), ""), code);
    }

    /** What to open or type (a link, a code) stands on a line of its own. */
    private static String text(Copy copy, String own) {
        return copy.heading() + "\n\n"
                + copy.textLead() + "\n\n"
                + (own == null ? "" : own + "\n\n")
                + copy.note() + "\n\n"
                + "-- \n" + TAGLINE + "\n";
    }

    private static String button(String url, String words) {
        return """
                            <table role="presentation" cellspacing="0" cellpadding="0" border="0">
                              <tr>
                                <td bgcolor="#151618" style="border-radius:10px">
                                  <a href="%1$s" target="_blank" style="display:inline-block;padding:14px 26px;border-radius:10px;font-family:Arial,Helvetica,sans-serif;font-size:16px;font-weight:bold;line-height:20px;color:#ffffff;text-decoration:none">%2$s</a>
                                </td>
                              </tr>
                            </table>""".formatted(url, words);
    }

    /** The code, large, in one piece: a double click selects all of it. */
    private static String digits(String code) {
        return """
                            <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" border="0">
                              <tr>
                                <td align="center" bgcolor="#f4f4f5" style="border-radius:12px;padding:20px 16px;font-family:Consolas,Menlo,'Courier New',monospace;font-size:34px;font-weight:bold;line-height:40px;letter-spacing:6px;color:#18181b">%1$s</td>
                              </tr>
                            </table>""".formatted(code);
    }

    private static String html(Copy copy, String action, String below) {
        return """
                <!doctype html>
                <html lang="pl">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta name="color-scheme" content="light">
                <meta name="supported-color-schemes" content="light">
                <title>%1$s</title>
                </head>
                <body style="margin:0;padding:0;background:#f4f4f5;-webkit-text-size-adjust:100%%">
                <div style="display:none;max-height:0;overflow:hidden;opacity:0;color:transparent;font-size:1px;line-height:1px">%2$s</div>
                <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" border="0" style="background:#f4f4f5">
                  <tr>
                    <td align="center" style="padding:40px 16px">
                      <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" border="0" style="max-width:520px">
                        <tr>
                          <td style="padding:0 4px 20px">
                            <img src="cid:%8$s" width="132" height="30" alt="CodeLobby" style="display:block;width:132px;height:30px;border:0;outline:none;text-decoration:none;font-family:Arial,Helvetica,sans-serif;font-size:18px;font-weight:bold;color:#151618">
                          </td>
                        </tr>
                        <tr>
                          <td style="background:#ffffff;border:1px solid #e4e4e7;border-radius:16px;padding:40px 36px;font-family:Arial,Helvetica,sans-serif;color:#18181b">
                            <h1 style="margin:0 0 16px;font-size:24px;line-height:32px;font-weight:bold;letter-spacing:-0.3px;color:#18181b">%3$s</h1>
                            <p style="margin:0 0 28px;font-size:16px;line-height:26px;color:#3f3f46">%4$s</p>
%5$s
                            <p style="margin:28px 0 0;font-size:14px;line-height:22px;color:#52525b">%6$s</p>
%9$s
                          </td>
                        </tr>
                        <tr>
                          <td align="center" style="padding:24px 16px 0;font-family:Arial,Helvetica,sans-serif;font-size:12px;line-height:18px;color:#71717a">
                            %7$s<br>Wiadomość wysłana automatycznie.
                          </td>
                        </tr>
                      </table>
                    </td>
                  </tr>
                </table>
                </body>
                </html>
                """.formatted(
                HtmlUtils.htmlEscape(copy.subject()),
                HtmlUtils.htmlEscape(copy.preheader()),
                HtmlUtils.htmlEscape(copy.heading()),
                HtmlUtils.htmlEscape(copy.lead()),
                action,
                HtmlUtils.htmlEscape(copy.note()),
                HtmlUtils.htmlEscape(TAGLINE),
                LOGO_ID,
                below);
    }

    /** Below the button: the link to copy, for mail programs where the button does not work. */
    private static String fallback(String url) {
        return """
                <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" border="0">
                  <tr><td style="padding:28px 0 0"><div style="border-top:1px solid #e4e4e7;font-size:0;line-height:0">&nbsp;</div></td></tr>
                </table>
                <p style="margin:20px 0 6px;font-size:13px;line-height:20px;color:#71717a">Przycisk nie działa? Skopiuj ten link do przeglądarki:</p>
                <p style="margin:0;font-size:13px;line-height:20px;word-break:break-all"><a href="%1$s" target="_blank" style="color:#4f46e5;text-decoration:underline">%1$s</a></p>
                """.formatted(url);
    }
}
