package com.mobilemoney.gateway.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/**
 * A webhook to a plain http:// URL arrives whole over HTTP/1.1. The JDK client's default, HTTP/2, would send
 * "Upgrade: h2c" first, which servers such as Node's (and so Next.js apps) drop, so the body never arrives.
 */
class WebhookSenderTest {

    record Received(String requestLine, List<String> headers, String body) {}

    @Test
    void aWebhookGoesOverHttp11WithoutAnUpgradeAndWithItsBody() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CompletableFuture<Received> received = CompletableFuture.supplyAsync(() -> accept(server));
            var props = new GatewayProperties(null, null, null, null,
                    new GatewayProperties.Webhooks(Duration.ofSeconds(2), Duration.ofSeconds(5), List.of(),
                            Duration.ofMinutes(1), Duration.ofSeconds(5), 10),
                    null, null, null, null, null, null, null, null, null, null);
            WebhookSender sender = new WebhookSender(props, Clock.systemUTC());
            String payload = "{\"type\":\"payment.succeeded\"}";

            WebhookSender.Result result = sender.send(new WebhookDelivery(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), "payment.succeeded", "http://localhost:" + server.getLocalPort() + "/hook",
                    payload, WebhookDelivery.Status.PENDING, 0, Instant.now(), null, null, Instant.now(), null),
                    "secret");

            Received r = received.get(5, TimeUnit.SECONDS);
            assertThat(result.delivered()).isTrue();
            assertThat(r.requestLine()).isEqualTo("POST /hook HTTP/1.1");
            assertThat(r.headers()).noneMatch(h -> h.toLowerCase(Locale.ROOT).startsWith("upgrade:"))
                    .noneMatch(h -> h.toLowerCase(Locale.ROOT).startsWith("http2-settings:"));
            assertThat(r.body()).isEqualTo(payload);
        }
    }

    private static Received accept(ServerSocket server) {
        try (Socket s = server.accept()) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = in.readLine();
            List<String> headers = new ArrayList<>();
            int length = 0;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                headers.add(line);
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(15).trim());
                }
            }
            char[] body = new char[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            OutputStream out = s.getOutputStream();
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new Received(requestLine, headers, new String(body, 0, read));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
