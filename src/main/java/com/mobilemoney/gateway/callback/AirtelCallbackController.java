package com.mobilemoney.gateway.callback;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.payment.Payment;
import com.mobilemoney.gateway.payment.ProviderSelector;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.airtel.AirtelMoneyProvider;

/**
 * Airtel Money callback (URL configured in the Airtel developer portal):
 * <pre>{"transaction":{"id":"...","message":"...","status_code":"TS","airtel_money_id":"..."},"hash":"..."}</pre>
 * {@code hash} is only present with "callback authentication" enabled; when the credentials have a
 * {@code callbackHashKey}, callbacks without a valid hash are refused. Either way the status is re-queried from
 * Airtel before anything changes.
 */
@RestController
class AirtelCallbackController {

    private static final Logger log = LoggerFactory.getLogger(AirtelCallbackController.class);

    private final CallbackProcessor processor;
    private final ProviderSelector selector;
    private final JsonMapper json;

    AirtelCallbackController(CallbackProcessor processor, ProviderSelector selector, JsonMapper json) {
        this.processor = processor;
        this.selector = selector;
        this.json = json;
    }

    @PostMapping("/callbacks/airtel")
    ResponseEntity<Void> callback(@RequestBody(required = false) String body) {
        JsonNode node;
        try {
            node = body == null || body.isBlank() ? null : json.readTree(body);
        } catch (JacksonException e) {
            node = null;
        }
        JsonNode txn = node == null ? null : node.get("transaction");
        if (txn == null || !txn.isObject()) {
            log.warn("Airtel callback with unreadable body ignored");
            return ResponseEntity.badRequest().build();
        }
        String providerRef = AirtelMoneyProvider.providerRef(txn.path("id").asString(null));
        Payment payment = providerRef == null ? null
                : processor.find(ProviderCode.AIRTEL, null, providerRef).orElse(null);
        if (payment == null) {
            log.warn("Airtel callback for unknown transaction ignored");
            return ResponseEntity.ok().build();
        }
        String hashKey = callbackHashKey(payment);
        if (hashKey != null && !verifyHash(hashKey, json.writeValueAsString(txn), node.path("hash").asString(null))) {
            log.warn("Airtel callback for payment {} has a missing or invalid hash; ignored", payment.getId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        processor.submit(payment, detail(txn));
        return ResponseEntity.ok().build();
    }

    /**
     * Airtel callback authentication: {@code hash = base64(HMAC-SHA256(key, transaction JSON))}.
     * The transaction object is re-serialised compactly, in the order received.
     */
    static boolean verifyHash(String key, String transactionJson, String hash) {
        if (hash == null || hash.isBlank()) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(transactionJson.getBytes(StandardCharsets.UTF_8));
            byte[] given = Base64.getDecoder().decode(hash.trim());
            return MessageDigest.isEqual(expected, given);
        } catch (IllegalArgumentException e) {
            return false;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String callbackHashKey(Payment payment) {
        try {
            return selector.selectFor(payment).credentials() instanceof ProviderCredentials.Airtel a
                    ? a.callbackHashKey() : null;
        } catch (ApiException e) {
            // Credentials removed since the payment was made: skip the hash; the status re-check still applies.
            return null;
        }
    }

    private static Map<String, Object> detail(JsonNode txn) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("provider", "AIRTEL");
        for (String f : new String[] {"status_code", "airtel_money_id"}) {
            JsonNode v = txn.path(f);
            if (v.isValueNode() && !v.isNull()) {
                String s = v.asString();
                d.put(f, s.length() > 100 ? s.substring(0, 100) : s);
            }
        }
        return d;
    }
}
