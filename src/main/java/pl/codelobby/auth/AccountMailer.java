package pl.codelobby.auth;

import jakarta.annotation.PreDestroy;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.core.io.ClassPathResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends the account e-mails (codes, password links) over SMTP, so any provider works
 * by configuration alone: Gmail (an app password), Resend, Brevo, Amazon SES. Sent in the
 * background: the request does not wait for the mail server, and a slow one cannot tell
 * anybody whether an address has an account.
 *
 * <p>Without MAIL_HOST (local development) codes and links go to the server's log instead; with
 * MAIL_REQUIRED=true (the server) the application does not start without a mail server.
 */
@Component
public class AccountMailer {

    private static final Logger log = LoggerFactory.getLogger(AccountMailer.class);

    /** One message: plain text and the same in HTML; link: what the person needs from it (a link or a code). */
    public record Mail(String to, String subject, String text, String html, String link) {
        /** A code stands in its e-mail's subject, but never in the log of what was sent. */
        String loggedSubject() {
            return subject.replaceAll("\\d{6}", "******");
        }
    }

    private final JavaMailSenderImpl sender;
    private final String from;
    private final ExecutorService sending = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "account-mail");
        thread.setDaemon(true);
        return thread;
    });

    public AccountMailer(
            @Value("${app.mail.host:}") String host,
            @Value("${app.mail.port:587}") int port,
            @Value("${app.mail.username:}") String username,
            @Value("${app.mail.password:}") String password,
            @Value("${app.mail.from:}") String from,
            @Value("${app.mail.security:starttls}") String security,
            @Value("${app.mail.required:false}") boolean required
    ) {
        if (host == null || host.isBlank()) {
            if (required) {
                throw new IllegalStateException("MAIL_REQUIRED is set but MAIL_HOST is empty: e-mails could not be sent");
            }
            log.warn("No mail server (MAIL_HOST): codes and links are written to this log instead");
            this.sender = null;
            this.from = null;
            return;
        }
        if (from == null || from.isBlank()) {
            throw new IllegalStateException("MAIL_FROM is empty: set the sender, e.g. CodeLobby <no-reply@codelobby.dev>");
        }
        JavaMailSenderImpl mail = new JavaMailSenderImpl();
        mail.setHost(host.trim());
        mail.setPort(port);
        mail.setDefaultEncoding(StandardCharsets.UTF_8.name());
        if (username != null && !username.isBlank()) {
            mail.setUsername(username.trim());
            mail.setPassword(password);
        }
        Properties properties = mail.getJavaMailProperties();
        properties.put("mail.smtp.auth", String.valueOf(username != null && !username.isBlank()));
        switch (security.trim().toLowerCase()) {
            case "ssl" -> properties.put("mail.smtp.ssl.enable", "true");
            case "none" -> { }
            default -> {
                properties.put("mail.smtp.starttls.enable", "true");
                properties.put("mail.smtp.starttls.required", "true");
            }
        }
        properties.put("mail.smtp.connectiontimeout", "10000");
        properties.put("mail.smtp.timeout", "15000");
        properties.put("mail.smtp.writetimeout", "15000");
        this.sender = mail;
        this.from = from.trim();
    }

    public void send(Mail mail) {
        if (sender == null) {
            log.warn("No mail server: e-mail \"{}\" to {}: {}", mail.subject(), mail.to(), mail.link());
            return;
        }
        sending.execute(() -> {
            try {
                sender.send(message(sender.createMimeMessage(), mail));
                log.info("Sent \"{}\" to {}", mail.loggedSubject(), mail.to());
            } catch (MessagingException | RuntimeException failure) {
                log.error("Could not send \"{}\" to {}: {}", mail.loggedSubject(), mail.to(), failure.getMessage());
            }
        });
    }

    /** The message: text and HTML alternatives, and the logo the HTML shows (by Content-ID). */
    MimeMessage message(MimeMessage message, Mail mail) throws MessagingException {
        var helper = new MimeMessageHelper(message, true, StandardCharsets.UTF_8.name());
        helper.setFrom(from);
        helper.setTo(mail.to());
        helper.setSubject(mail.subject());
        helper.setText(mail.text(), mail.html());
        helper.addInline(AccountMails.LOGO_ID, new ClassPathResource(AccountMails.LOGO), "image/png");
        return message;
    }

    @PreDestroy
    void stop() {
        sending.shutdown();
    }
}
