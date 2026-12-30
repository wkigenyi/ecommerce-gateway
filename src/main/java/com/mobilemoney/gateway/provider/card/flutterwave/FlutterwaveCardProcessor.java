package com.mobilemoney.gateway.provider.card.flutterwave;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;
import com.mobilemoney.gateway.provider.ProviderHttp;
import com.mobilemoney.gateway.provider.card.CardDetails;
import com.mobilemoney.gateway.provider.card.CardNotification;
import com.mobilemoney.gateway.provider.card.CardPaymentStatus;
import com.mobilemoney.gateway.provider.card.CardProcessor;
import com.mobilemoney.gateway.provider.card.HostedPayment;
import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/**
 * Flutterwave's hosted checkout (v3 "Standard"), on the platform's own Flutterwave account: card money is always
 * aggregated (docs/accounting-design.md 10.2). The payer pays on Flutterwave's page; the gateway never sees the card.
 *
 * <ul>
 *   <li>Page: {@code POST /v3/payments} with our reference as {@code tx_ref}, card only, the link lasting no longer
 *       than the payment waits ({@code gateway.cards.pending-timeout}).</li>
 *   <li>Status: {@code GET /v3/transactions/verify_by_reference?tx_ref=}. A {@code failed} charge is reported as
 *       still PENDING: the payer can try another card on the same page, and the payment expires on its own if they
 *       don't. Success counts only for the amount and currency asked for (the caller checks).</li>
 *   <li>Webhooks: {@code charge.completed}, authenticated by the {@code verif-hash} header against the secret hash
 *       set on the dashboard, compared in constant time; never believed, only a reason to check the status.</li>
 *   <li>Refunds: {@code POST /v3/transactions/{id}/refund}, then {@code GET /v3/refunds/{id}} until paid or failed.</li>
 *   <li>Settlements and chargebacks are read for {@link FlutterwaveSync}.</li>
 * </ul>
 * Bodies are never logged: verify responses and webhooks carry card details (first six and last four digits). Only
 * {@link CardDetails} (brand, last four) leaves this class.
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.flutterwave.enabled", havingValue = "true")
public class FlutterwaveCardProcessor implements CardProcessor {

    private static final Logger log = LoggerFactory.getLogger(FlutterwaveCardProcessor.class);
    static final String HASH_HEADER = "verif-hash";

    /** One settlement as Flutterwave lists it, with its transactions when fetched alone. */
    public record Settlement(String id, String status, String currency, LocalDate processedOn, long grossAmount,
                             long appFee, long merchantFee, long chargeback, long refund, long stampDuty,
                             long netAmount, String bankReference, List<SettlementTransaction> transactions) {}

    public record SettlementTransaction(String txRef, String id, long chargedAmount, long settlementAmount) {}

    public record Chargeback(String id, long amount, String status, String txRef, String comment,
                             LocalDate dueDate) {}

    private final GatewayProperties.Flutterwave config;
    private final RestClient http;
    private final JsonMapper json;
    private final long sessionMinutes;

    @Autowired
    public FlutterwaveCardProcessor(GatewayProperties props, RestClient.Builder builder, JsonMapper json) {
        this(props.providers().flutterwave(), props.cardSettings().pendingTimeout(), builder, json);
    }

    FlutterwaveCardProcessor(GatewayProperties.Flutterwave config, Duration pendingTimeout, RestClient.Builder builder,
                             JsonMapper json) {
        if (config.customerEmail() == null || config.customerEmail().isBlank()) {
            throw new IllegalStateException(
                    "gateway.providers.flutterwave.customer-email is required when Flutterwave is enabled");
        }
        if (config.forTestPayments()) {
            requireTestKeys(config);
        }
        this.config = config;
        this.json = json;
        // Flutterwave's session_duration is in minutes, at most 1440.
        this.sessionMinutes = Math.clamp(pendingTimeout.toMinutes(), 1, 1440);
        this.http = ProviderHttp.client(builder, config.baseUrl(), config.connectTimeout(), config.readTimeout());
        log.info("Flutterwave card adapter enabled: {} (test keys {}, live keys {})", config.baseUrl(),
                blank(config.testSecretKey()) ? "not set" : "set", blank(config.liveSecretKey()) ? "not set" : "set");
    }

    /** A live key here would charge real cards for TEST payments. Flutterwave's test keys have _TEST in them. */
    private static void requireTestKeys(GatewayProperties.Flutterwave config) {
        if (blank(config.testSecretKey()) || blank(config.testWebhookHash())) {
            throw new IllegalStateException("FLUTTERWAVE_FOR_TEST_PAYMENTS=true needs FLUTTERWAVE_TEST_SECRET_KEY and "
                    + "FLUTTERWAVE_TEST_WEBHOOK_HASH");
        }
        if (!config.testSecretKey().contains("_TEST")) {
            throw new IllegalStateException("FLUTTERWAVE_TEST_SECRET_KEY is not a test key (those have _TEST in them). "
                    + "Copy the secret key with the Flutterwave dashboard in Test mode");
        }
    }

    @Override
    public ProviderCode code() {
        return ProviderCode.FLUTTERWAVE;
    }

    @Override
    public Optional<ProviderCredentials> platformCredentials(ApiEnvironment environment) {
        String key = environment == ApiEnvironment.LIVE ? config.liveSecretKey() : config.testSecretKey();
        String hash = environment == ApiEnvironment.LIVE ? config.liveWebhookHash() : config.testWebhookHash();
        if (blank(key) || blank(hash)) {
            return Optional.empty();
        }
        return Optional.of(new ProviderCredentials.Flutterwave(key.trim(), hash.trim()));
    }

    @Override
    public HostedPayment createHostedPayment(HostedPaymentRequest request, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tx_ref", request.reference());
        body.put("amount", request.amount());
        body.put("currency", request.currency());
        body.put("redirect_url", request.returnUrl());
        body.put("payment_options", "card");
        body.put("customer", Map.of("email", config.customerEmail()));
        Map<String, Object> customizations = new LinkedHashMap<>();
        customizations.put("title", truncate(request.merchantName(), 60));
        if (request.description() != null) {
            customizations.put("description", truncate(request.description(), 100));
        }
        body.put("customizations", customizations);
        body.put("configuration", Map.of("session_duration", sessionMinutes));
        body.put("meta", Map.of("payment_id", request.paymentId().toString()));

        ProviderHttp.Response r = send("create payment", http.post().uri("/v3/payments")
                .headers(h -> h.setBearerAuth(creds.secretKey()))
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body)));
        JsonNode res = ProviderHttp.parse(json, r.body());
        String link = res == null ? "" : res.path("data").path("link").asString("");
        if (!r.is2xx() || link.isBlank() || !(link.startsWith("https://") || link.startsWith("http://"))) {
            throw ProviderException.rejected("FLW_" + r.status(), "Flutterwave gave no payment page (HTTP " + r.status()
                    + "): " + message(res));
        }
        return new HostedPayment(link, "hosted");
    }

    @Override
    public CardPaymentStatus checkStatus(String reference, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        ProviderHttp.Response r = send("verify", http.get()
                .uri(u -> u.path("/v3/transactions/verify_by_reference").queryParam("tx_ref", reference).build())
                .headers(h -> h.setBearerAuth(creds.secretKey())));
        JsonNode res = ProviderHttp.parse(json, r.body());
        if (!r.is2xx() || res == null || !"success".equals(res.path("status").asString())) {
            if (r.status() >= 500 || r.status() == 401 || r.status() == 403 || r.status() == 429) {
                throw ProviderException.unavailable("Flutterwave verify returned HTTP " + r.status() + ": "
                        + message(res), null);
            }
            // No charge under this reference yet: the payer has not paid on the page.
            return CardPaymentStatus.notFound();
        }
        JsonNode d = res.path("data");
        String status = d.path("status").asString("").toLowerCase();
        CardDetails card = CardDetails.ofNullable(d.path("card").path("type").asString(null),
                d.path("card").path("last_4digits").asString(null));
        return switch (status) {
            case "successful" -> CardPaymentStatus.successful(status, d.path("id").asString(),
                    Math.round(d.path("amount").asDouble()), d.path("currency").asString(null), card);
            // The payer may try again on the same page; the payment expires if they don't.
            case "failed" -> new CardPaymentStatus(com.mobilemoney.gateway.provider.ProviderOutcome.PENDING, status,
                    "The card was declined", null, null, null, card);
            default -> CardPaymentStatus.pending(status.isBlank() ? "unknown" : status);
        };
    }

    @Override
    public Optional<CardNotification> readNotification(InboundNotification inbound) {
        JsonNode body = ProviderHttp.parse(json, inbound.body());
        if (body == null || !"charge.completed".equals(body.path("event").asString())) {
            return Optional.empty();
        }
        String ref = body.path("data").path("tx_ref").asString("");
        if (ref.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new CardNotification(ref, body.path("data").path("status").asString(null),
                body.path("data").path("id").asString(null)));
    }

    @Override
    public boolean isAuthentic(InboundNotification inbound, ProviderCredentials credentials) {
        String sent = inbound.header(HASH_HEADER);
        if (sent == null || !(credentials instanceof ProviderCredentials.Flutterwave f)) {
            return false;
        }
        return MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8),
                f.webhookHash().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Refund refund(String processorTransactionId, long amount, String comment, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        if (processorTransactionId == null || !processorTransactionId.matches("\\d+")) {
            throw ProviderException.rejected("FLW_NO_TRANSACTION", "The payment has no Flutterwave transaction id");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amount);
        if (comment != null) {
            body.put("comments", truncate(comment, 200));
        }
        ProviderHttp.Response r = send("refund", http.post().uri("/v3/transactions/{id}/refund", processorTransactionId)
                .headers(h -> h.setBearerAuth(creds.secretKey()))
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body)));
        JsonNode res = ProviderHttp.parse(json, r.body());
        if (!r.is2xx() || res == null || !"success".equals(res.path("status").asString())) {
            if (r.status() >= 500) {
                throw ProviderException.unavailable("Flutterwave refund returned HTTP " + r.status()
                        + "; check the dashboard before trying again: " + message(res), null);
            }
            throw ProviderException.rejected("FLW_" + r.status(), "Flutterwave refused the refund: " + message(res));
        }
        JsonNode d = res.path("data");
        String status = d.path("status").asString("pending");
        if (refundResult(status) == RefundResult.FAILED) {
            throw ProviderException.rejected("FLW_REFUND_FAILED", "Flutterwave could not make the refund: " + status);
        }
        return new Refund(d.path("id").asString(), status, refundResult(status));
    }

    @Override
    public RefundCheck checkRefund(String refundId, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        ProviderHttp.Response r = send("refund status", http.get().uri("/v3/refunds/{id}", refundId)
                .headers(h -> h.setBearerAuth(creds.secretKey())));
        JsonNode res = ProviderHttp.parse(json, r.body());
        // Documented as the refund itself; the other endpoints wrap theirs in "data".
        JsonNode d = res != null && res.path("data").isObject() ? res.path("data") : res;
        if (!r.is2xx() || d == null || !d.has("amount_refunded")) {
            throw ProviderException.unavailable("Flutterwave refund status returned HTTP " + r.status() + ": "
                    + message(res), null);
        }
        String status = d.path("status").asString("unknown");
        return new RefundCheck(status, whole(d, "amount_refunded"), refundResult(status));
    }

    /**
     * Flutterwave's "completed" only means the refund was started; "completed-mpgs" ("completedmpgs" in its list) and
     * the like mean the customer was paid.
     */
    static RefundResult refundResult(String status) {
        String s = status == null ? "" : status.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "");
        return switch (s) {
            case "completedmpgs", "completedpreauth", "completedbanktransfer", "completedmomo", "completedoffline",
                 "successful" -> RefundResult.PAID;
            default -> s.startsWith("failed") || s.startsWith("rejected") || s.startsWith("declined")
                    ? RefundResult.FAILED : RefundResult.IN_PROGRESS;
        };
    }

    // --- settlements and chargebacks (LIVE account), for FlutterwaveSync ---

    /** One page of settlements between the two dates, without their transactions. */
    public List<Settlement> settlements(LocalDate from, LocalDate to, int page, ProviderCredentials credentials) {
        JsonNode res = getData("settlements", "/v3/settlements?from=" + from + "&to=" + to + "&page=" + page,
                credentials);
        List<Settlement> out = new ArrayList<>();
        for (JsonNode s : res.path("data")) {
            out.add(settlement(s, List.of()));
        }
        return out;
    }

    /** One settlement with its transactions. */
    public Settlement settlement(String id, ProviderCredentials credentials) {
        JsonNode d = getData("settlement", "/v3/settlements/" + id, credentials).path("data");
        List<SettlementTransaction> txs = new ArrayList<>();
        for (JsonNode t : d.path("transactions")) {
            txs.add(new SettlementTransaction(t.path("tx_ref").asString(""), t.path("id").asString(null),
                    Math.round(t.path("charged_amount").asDouble()), Math.round(t.path("settlement_amount").asDouble())));
        }
        return settlement(d, txs);
    }

    /** One page of chargebacks raised between the two dates. */
    public List<Chargeback> chargebacks(LocalDate from, LocalDate to, int page, ProviderCredentials credentials) {
        JsonNode res = getData("chargebacks", "/v3/chargebacks?from=" + from + "&to=" + to + "&page=" + page,
                credentials);
        List<Chargeback> out = new ArrayList<>();
        for (JsonNode c : res.path("data")) {
            String due = c.path("due_date").asString("");
            out.add(new Chargeback(c.path("id").asString(), Math.round(c.path("amount").asDouble()),
                    c.path("status").asString("").toLowerCase(), c.path("tx_ref").asString(""),
                    c.path("comment").asString(null), due.length() >= 10 ? LocalDate.parse(due.substring(0, 10)) : null));
        }
        return out;
    }

    /** Accepts a chargeback (the merchant does not contest it) or declines it (contests it, with evidence). */
    public void respondToChargeback(String id, boolean accept, String comment, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        ProviderHttp.Response r = send("chargeback", http.put().uri("/v3/chargebacks/{id}", id)
                .headers(h -> h.setBearerAuth(creds.secretKey()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(Map.of("action", accept ? "accept" : "decline", "comment",
                        truncate(comment == null ? (accept ? "Accepted" : "Declined") : comment, 500)))));
        if (!r.is2xx()) {
            JsonNode res = ProviderHttp.parse(json, r.body());
            throw r.status() >= 500
                    ? ProviderException.unavailable("Flutterwave chargeback answer returned HTTP " + r.status(), null)
                    : ProviderException.rejected("FLW_" + r.status(), "Flutterwave refused: " + message(res));
        }
    }

    private Settlement settlement(JsonNode s, List<SettlementTransaction> txs) {
        String processed = s.path("processed_date").asString("");
        return new Settlement(s.path("id").asString(), s.path("status").asString("").toLowerCase(),
                s.path("currency").asString("UGX"),
                processed.length() >= 10 ? LocalDate.parse(processed.substring(0, 10)) : null,
                whole(s, "gross_amount"), whole(s, "app_fee"), whole(s, "merchant_fee"), whole(s, "chargeback"),
                whole(s, "refund"), whole(s, "stampduty_charge"), whole(s, "net_amount"),
                s.path("processor_ref").asString(null), txs);
    }

    private JsonNode getData(String what, String path, ProviderCredentials credentials) {
        ProviderCredentials.Flutterwave creds = flutterwave(credentials);
        ProviderHttp.Response r = send(what, http.get().uri(path).headers(h -> h.setBearerAuth(creds.secretKey())));
        JsonNode res = ProviderHttp.parse(json, r.body());
        if (!r.is2xx() || res == null || !"success".equals(res.path("status").asString())) {
            String m = message(res);
            if (r.status() == 400 && m.toLowerCase().contains("no ")) {
                // "No settlement record found": nothing in the period.
                return json.createObjectNode();
            }
            throw ProviderException.unavailable("Flutterwave " + what + " returned HTTP " + r.status() + ": " + m, null);
        }
        return res;
    }

    private ProviderHttp.Response send(String what, RestClient.RequestHeadersSpec<?> spec) {
        try {
            return ProviderHttp.exchange(spec);
        } catch (RestClientException e) {
            throw ProviderException.unavailable("Flutterwave " + what + " failed: " + ProviderHttp.rootMessage(e), e);
        }
    }

    private static long whole(JsonNode n, String field) {
        return Math.round(n.path(field).asDouble(0));
    }

    /** Flutterwave's own message, never the body (which may carry card details). */
    private static String message(JsonNode res) {
        String m = res == null ? "" : res.path("message").asString("");
        return m.isBlank() ? "(no message)" : truncate(m, 200);
    }

    private static ProviderCredentials.Flutterwave flutterwave(ProviderCredentials c) {
        if (c instanceof ProviderCredentials.Flutterwave f) {
            return f;
        }
        throw new IllegalArgumentException("Not Flutterwave credentials: " + c);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }
}
