package com.mobilemoney.gateway.messaging;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.provider.ProviderHttp;

/**
 * Sends one message through a provider, as configured ({@link MessagingSettings.Config}). Message bodies are never
 * logged (they can carry what a merchant owes); only the recipient, masked, and the outcome.
 */
@Component
public class Messengers {

    private static final Logger log = LoggerFactory.getLogger(Messengers.class);

    /** The message was not sent. {@code retryable}: try again later (network, provider down). */
    public static class Failure extends RuntimeException {
        public final boolean retryable;

        public Failure(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }
    }

    private final RestClient.Builder http;
    private final JsonMapper json;

    public Messengers(RestClient.Builder http, JsonMapper json) {
        this.http = http;
        this.json = json;
    }

    /** Sends it; returns the provider's id for the message, or null when it gives none. */
    public String send(MessagingSettings.Config c, String recipient, String subject, String body) {
        return send(c, recipient, subject, body, null);
    }

    /** {@code attachment} may be null; an SMS never carries one. */
    public String send(MessagingSettings.Config c, String recipient, String subject, String body,
                       MessageAttachments.Attachment attachment) {
        return switch (c.provider()) {
            case NONE -> throw new Failure("No " + c.channel() + " provider is set", false);
            case SMTP -> smtp(c, recipient, subject, body, attachment);
            case AFRICAS_TALKING -> africasTalking(c, recipient, body);
        };
    }

    private String smtp(MessagingSettings.Config c, String to, String subject, String body,
                        MessageAttachments.Attachment attachment) {
        Map<String, String> s = c.settings();
        JavaMailSenderImpl mail = new JavaMailSenderImpl();
        mail.setHost(s.get("host"));
        mail.setPort(Integer.parseInt(s.getOrDefault("port", "587")));
        if (s.get("username") != null && !s.get("username").isBlank()) {
            mail.setUsername(s.get("username"));
            mail.setPassword(c.secret());
        }
        Properties p = mail.getJavaMailProperties();
        p.put("mail.smtp.auth", String.valueOf(s.get("username") != null && !s.get("username").isBlank()));
        p.put("mail.smtp.starttls.enable", s.getOrDefault("start-tls", "true"));
        p.put("mail.smtp.connectiontimeout", "10000");
        p.put("mail.smtp.timeout", "20000");
        p.put("mail.smtp.writetimeout", "20000");
        try {
            MimeMessage m = mail.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(m, attachment != null, "UTF-8");
            String fromName = s.get("from-name");
            h.setFrom(fromName == null || fromName.isBlank() ? new InternetAddress(s.get("from-address"))
                    : new InternetAddress(s.get("from-address"), fromName, "UTF-8"));
            h.setTo(to);
            h.setSubject(subject == null ? "" : subject);
            h.setText(body, false);
            if (attachment != null) {
                h.addAttachment(attachment.fileName(), new ByteArrayResource(attachment.content()),
                        attachment.contentType());
            }
            mail.send(m);
            log.info("Email sent to {}", mask(to));
            return m.getMessageID();
        } catch (MailAuthenticationException e) {
            throw new Failure("SMTP refused the login: " + e.getMessage(), false);
        } catch (MailException e) {
            throw new Failure("SMTP did not take the email: " + ProviderHttp.rootMessage(e), true);
        } catch (jakarta.mail.MessagingException | java.io.UnsupportedEncodingException | IllegalArgumentException e) {
            throw new Failure("The email could not be built: " + e.getMessage(), false);
        }
    }

    /**
     * Africa's Talking: {@code POST {base-url}/version1/messaging}, form fields username, to, message and (optional)
     * from, header {@code apiKey}. A recipient's statusCode 100 to 102 means accepted.
     */
    private String africasTalking(MessagingSettings.Config c, String to, String body) {
        Map<String, String> s = c.settings();
        RestClient client = ProviderHttp.client(http, s.getOrDefault("base-url", "https://api.africastalking.com"),
                Duration.ofSeconds(5), Duration.ofSeconds(20));
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", s.get("username"));
        form.add("to", "+" + international(to));
        form.add("message", body);
        if (s.get("sender-id") != null && !s.get("sender-id").isBlank()) {
            form.add("from", s.get("sender-id"));
        }
        ProviderHttp.Response r;
        try {
            r = ProviderHttp.exchange(client.post().uri("/version1/messaging")
                    .header("apiKey", c.secret())
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form));
        } catch (RestClientException e) {
            throw new Failure("Africa's Talking could not be reached: " + ProviderHttp.rootMessage(e), true);
        }
        if (r.status() == 401 || r.status() == 403) {
            throw new Failure("Africa's Talking refused the API key (HTTP " + r.status() + ")", false);
        }
        if (!r.is2xx()) {
            throw new Failure("Africa's Talking returned HTTP " + r.status() + ": " + truncate(r.body()),
                    r.status() >= 500 || r.status() == 429);
        }
        JsonNode recipient = ProviderHttp.parse(json, r.body()) == null ? null
                : ProviderHttp.parse(json, r.body()).path("SMSMessageData").path("Recipients").path(0);
        if (recipient == null || recipient.isMissingNode()) {
            JsonNode d = ProviderHttp.parse(json, r.body());
            throw new Failure("Africa's Talking sent to nobody: "
                    + (d == null ? "" : d.path("SMSMessageData").path("Message").asString("")), false);
        }
        int code = recipient.path("statusCode").asInt(0);
        if (code < 100 || code > 102) {
            throw new Failure("Africa's Talking did not send it: " + recipient.path("status").asString("?"),
                    code == 500 || code == 501 || code == 502);
        }
        log.info("SMS sent to {}", mask(to));
        return recipient.path("messageId").asString(null);
    }

    /** A Ugandan mobile number in any common form, as 256XXXXXXXXX. */
    static String international(String number) {
        try {
            return Msisdn.parse(number).value();
        } catch (com.mobilemoney.gateway.common.error.ApiException e) {
            throw new Failure("Not a mobile number: " + mask(number), false);
        }
    }

    static String mask(String recipient) {
        if (recipient == null || recipient.length() < 5) {
            return "***";
        }
        int at = recipient.indexOf('@');
        return at > 1 ? recipient.charAt(0) + "***" + recipient.substring(at)
                : "***" + recipient.substring(recipient.length() - 3);
    }

    private static String truncate(String s) {
        return s == null ? "" : s.length() <= 200 ? s : s.substring(0, 200);
    }
}
