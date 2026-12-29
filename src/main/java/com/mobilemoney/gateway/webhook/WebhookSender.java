package com.mobilemoney.gateway.webhook;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.WebhookTargets;

/**
 * Sends one signed webhook over HTTP. Redirects are not followed; any non-2xx response is a failure. Uses Apache
 * HttpClient because it lets {@link WebhookTargets} choose the addresses it connects to; with the JDK's client the
 * name could resolve to another address between the check and the connection.
 */
@Component
public class WebhookSender {

    static final String USER_AGENT = "MobileMoneyGateway-Webhooks/1.0";
    private static final int ERROR_BODY_CHARS = 300;

    public record Result(boolean delivered, Integer statusCode, String error) {}

    private final CloseableHttpClient http;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("webhook-deadlines").factory());
    private final Duration timeout;
    private final Clock clock;

    public WebhookSender(GatewayProperties props, WebhookTargets targets, Clock clock) {
        this.timeout = props.webhooks().readTimeout();
        this.clock = clock;
        Timeout connect = Timeout.of(props.webhooks().connectTimeout());
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new DnsResolver() {
                    @Override
                    public InetAddress[] resolve(String host) throws UnknownHostException {
                        return targets.resolve(host);
                    }

                    @Override
                    public String resolveCanonicalHostname(String host) {
                        return host;
                    }
                })
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(connect).build())
                .setMaxConnTotal(200)
                .setMaxConnPerRoute(20)
                .build();
        this.http = HttpClients.custom()
                .setConnectionManager(connections)
                .setConnectionReuseStrategy((request, response, context) -> false)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(connect)
                        .setResponseTimeout(Timeout.of(timeout))
                        // No "Upgrade" header: servers such as Node's drop a plain http:// request that has one.
                        .setProtocolUpgradeEnabled(false)
                        .build())
                .setUserAgent(USER_AGENT)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableContentCompression()
                .build();
    }

    public Result send(WebhookDelivery d, String secret) {
        long timestamp = clock.instant().getEpochSecond();
        HttpPost request;
        HttpHost host;
        try {
            URI uri = URI.create(d.targetUrl());
            host = HttpHost.create(uri);
            request = new HttpPost(uri);
        } catch (IllegalArgumentException e) {
            return new Result(false, null, "Invalid webhook URL: " + e.getMessage());
        }
        request.setHeader("X-Webhook-Id", d.id().toString());
        request.setHeader("X-Webhook-Event", d.eventType());
        request.setHeader(WebhookSigner.HEADER, WebhookSigner.sign(secret, timestamp, d.payload()));
        request.setEntity(new StringEntity(d.payload(),
                ContentType.create("application/json", StandardCharsets.UTF_8)));

        // The client's own timeouts are per read, so a server that trickles its answer needs an overall limit.
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            timedOut.set(true);
            request.cancel();
        }, timeout.toMillis(), TimeUnit.MILLISECONDS);
        try (ClassicHttpResponse response = http.executeOpen(host, request, null)) {
            int code = response.getCode();
            if (code >= 200 && code < 300) {
                return new Result(true, code, null);
            }
            String body = start(response.getEntity());
            return new Result(false, code, "HTTP " + code + (body.isBlank() ? "" : ": " + body));
        } catch (WebhookTargets.RefusedAddressException e) {
            return new Result(false, null, e.getMessage());
        } catch (java.net.SocketTimeoutException e) {
            return new Result(false, null, "Timed out after " + timeout);
        } catch (IOException e) {
            return new Result(false, null, timedOut.get() ? "Timed out after " + timeout
                    : e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            deadline.cancel(false);
        }
    }

    /** The start of an error reply. The rest is never read, however long it is. */
    private static String start(HttpEntity entity) throws IOException {
        if (entity == null) {
            return "";
        }
        InputStream in = entity.getContent();
        String text = in == null ? "" : new String(in.readNBytes(ERROR_BODY_CHARS * 4), StandardCharsets.UTF_8);
        text = text.replace("\u0000", ""); // PostgreSQL text cannot hold it
        return text.length() <= ERROR_BODY_CHARS ? text : text.substring(0, ERROR_BODY_CHARS) + "...";
    }

    @PreDestroy
    void close() throws IOException {
        deadlines.shutdownNow();
        http.close();
    }
}
