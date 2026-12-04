package pl.codelobby.auth;

import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** The e-mail as it leaves: text and HTML, the logo inside it, nothing fetched from the web. */
class AccountMailerTest {

    private final AccountMailer mailer = new AccountMailer(
            "smtp.example.invalid", 587, "", "", "CodeLobby <codelobby.app@gmail.com>", "starttls", false);

    @Test
    void sendsTextHtmlAndTheLogoInsideTheMessage() throws Exception {
        var mail = AccountMails.confirmEmailChange("ada@poczta.pl", "http://127.0.0.1:5187/verify-email?token=abc");
        MimeMessage message = mailer.message(new MimeMessage(Session.getInstance(new Properties())), mail);
        message.saveChanges();

        assertEquals("Potwierdź nowy adres e-mail w CodeLobby", message.getSubject());
        assertEquals("ada@poczta.pl", message.getAllRecipients()[0].toString());
        assertTrue(message.getFrom()[0].toString().contains("codelobby.app@gmail.com"));
        List<Part> parts = new ArrayList<>();
        collect(message, parts);
        Part logo = parts.stream()
                .filter(part -> "<codelobby-logo>".equals(header(part, "Content-ID")))
                .findFirst().orElseThrow();
        assertTrue(logo.isMimeType("image/png"));
        var bytes = new ByteArrayOutputStream();
        logo.getInputStream().transferTo(bytes);
        assertTrue(bytes.size() > 1000, "the logo is in the message");
        assertTrue(parts.stream().anyMatch(part -> mimeType(part, "text/plain")));
        assertTrue(mail.html().contains("src=\"cid:codelobby-logo\""));
        assertFalse(mail.html().contains("http://127.0.0.1:5187/favicon"), "nothing loaded from the web");
    }

    @Test
    void theTextsReadNaturally() {
        var confirm = AccountMails.confirmEmailChange("ada@poczta.pl", "https://codelobby.dev/verify-email?token=abc");
        var reset = AccountMails.resetPassword("ada@poczta.pl", "https://codelobby.dev/reset-password?token=abc");

        assertTrue(confirm.text().startsWith("Potwierdź nowy adres e-mail\n\nTen adres ma się stać adresem Twojego konta"));
        assertTrue(confirm.text().contains("https://codelobby.dev/verify-email?token=abc"));
        assertTrue(reset.html().contains("Ustaw nowe hasło"));
        assertFalse(confirm.html().contains("pewnie"));
    }

    @Test
    void aCodeIsInTheSubjectAndTheTextButNeverInTheLog() {
        for (var mail : List.of(
                AccountMails.signUpCode("ada@poczta.pl", "012345"),
                AccountMails.signInCode("ada@poczta.pl", "012345"))) {
            assertEquals("012345 to Twój kod do CodeLobby", mail.subject());
            assertTrue(mail.text().contains("\n\n012345\n\n"), mail.text());
            assertTrue(mail.html().contains(">012345</td>"), mail.html());
            assertFalse(mail.html().contains("href="), "nothing to click: a code is typed");
            assertFalse(mail.html().contains("%"  + "%"));
            assertEquals("****** to Twój kod do CodeLobby", mail.loggedSubject());
        }
    }

    private static void collect(Part part, List<Part> parts) throws Exception {
        parts.add(part);
        if (part.getContent() instanceof MimeMultipart multipart) {
            for (int index = 0; index < multipart.getCount(); index++) collect(multipart.getBodyPart(index), parts);
        }
    }

    private static boolean mimeType(Part part, String type) {
        try {
            return part.isMimeType(type);
        } catch (Exception failure) {
            return false;
        }
    }

    private static String header(Part part, String name) {
        try {
            String[] values = part.getHeader(name);
            return values == null ? null : values[0];
        } catch (Exception failure) {
            return null;
        }
    }
}
