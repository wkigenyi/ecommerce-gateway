package com.mobilemoney.gateway.webhook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;

import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Sends one signed webhook over HTTP. Redirects are not followed; any non-2xx response is a failure. */
@Component
public class WebhookSender {

    static final String USER_AGENT = "MobileMoneyGateway-Webhooks/1.0";

    public record Result(boolean delivered, Integer statusCode, String error) {}

    private final HttpClient http;
    private final Duration readTimeout;
    private final Clock clock;

    public WebhookSender(GatewayProperties props, Clock clock) {
        this.readTimeout = props.webhooks().readTimeout();
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                // HTTP/1.1: the JDK's default (HTTP/2) sends "Upgrade: h2c" to a plain http:// URL, which servers
                // such as Node's drop, so the webhook never arrives. Webhooks gain nothing from HTTP/2.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(props.webhooks().connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public Result send(WebhookDelivery d, String secret) {
        long timestamp = clock.instant().getEpochSecond();
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(d.targetUrl()))
                    .timeout(readTimeout)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .header("X-Webhook-Id", d.id().toString())
                    .header("X-Webhook-Event", d.eventType())
                    .header(WebhookSigner.HEADER, WebhookSigner.sign(secret, timestamp, d.payload()))
                    .POST(HttpRequest.BodyPublishers.ofString(d.payload(), StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException e) {
            return new Result(false, null, "Invalid webhook URL: " + e.getMessage());
        }
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                return new Result(true, code, null);
            }
            String body = response.body() == null ? "" : response.body();
            return new Result(false, code, "HTTP " + code + (body.isBlank() ? "" : ": " + abbreviate(body, 300)));
        } catch (HttpTimeoutException e) {
            return new Result(false, null, "Timed out after " + readTimeout);
        } catch (IOException e) {
            return new Result(false, null, e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, null, "Interrupted");
        }
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
