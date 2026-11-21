package com.mobilemoney.gateway.callback;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * MTN request-to-pay callback ({@code X-Callback-Url}). MTN sends the request-to-pay object, including our
 * {@code externalId} (the payment id). MTN has used both PUT and POST for this, so both are accepted.
 */
@RestController
class MtnCallbackController {

    private static final Logger log = LoggerFactory.getLogger(MtnCallbackController.class);

    private final CallbackProcessor processor;
    private final JsonMapper json;

    MtnCallbackController(CallbackProcessor processor, JsonMapper json) {
        this.processor = processor;
        this.json = json;
    }

    @RequestMapping(path = "/callbacks/mtn", method = {RequestMethod.POST, RequestMethod.PUT})
    ResponseEntity<Void> callback(@RequestBody(required = false) String body) {
        JsonNode node;
        try {
            node = body == null || body.isBlank() ? null : json.readTree(body);
        } catch (JacksonException e) {
            node = null;
        }
        if (node == null || !node.isObject()) {
            log.warn("MTN callback with unreadable body ignored");
            return ResponseEntity.badRequest().build();
        }
        UUID paymentId = parseUuid(node.path("externalId").asString(null));
        if (paymentId == null) {
            log.warn("MTN callback without a usable externalId ignored");
            return ResponseEntity.ok().build();
        }
        Map<String, Object> claimed = detail(node);
        processor.find(ProviderCode.MTN, paymentId, null).ifPresentOrElse(
                p -> processor.submit(p, claimed),
                () -> log.warn("MTN callback for unknown payment {} ignored", paymentId));
        // Always 200 for well-formed callbacks, so MTN doesn't keep retrying.
        return ResponseEntity.ok().build();
    }

    /** What MTN claimed, for the audit trail. Payer details are left out. */
    private static Map<String, Object> detail(JsonNode node) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("provider", "MTN");
        put(d, "status", node.path("status"));
        put(d, "financialTransactionId", node.path("financialTransactionId"));
        JsonNode reason = node.path("reason");
        put(d, "reason", reason.isObject() ? reason.path("code") : reason);
        return d;
    }

    private static void put(Map<String, Object> d, String key, JsonNode v) {
        if (v != null && v.isValueNode() && !v.isNull()) {
            String s = v.asString();
            d.put(key, s.length() > 100 ? s.substring(0, 100) : s);
        }
    }

    private static UUID parseUuid(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
