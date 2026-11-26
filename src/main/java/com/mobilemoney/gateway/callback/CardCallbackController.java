package com.mobilemoney.gateway.callback;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.card.InboundNotification;

/**
 * Card processor notifications: {@code POST /callbacks/cards/{processor}}, the processor's code in lower case
 * ({@code /callbacks/cards/mock} today). Unauthenticated at the door, like the other callbacks, and rate limited
 * per client IP; {@link CardNotifications} decides what a notification is worth.
 */
@RestController
class CardCallbackController {

    private final CardNotifications notifications;

    CardCallbackController(CardNotifications notifications) {
        this.notifications = notifications;
    }

    @PostMapping("/callbacks/cards/{processor}")
    ResponseEntity<Void> notification(@PathVariable String processor, @RequestHeader HttpHeaders headers,
                                      @RequestBody(required = false) String body) {
        ProviderCode code;
        try {
            code = ProviderCode.valueOf(processor.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
        Map<String, String> flat = new HashMap<>();
        headers.forEach((name, values) -> {
            if (!values.isEmpty()) {
                flat.put(name.toLowerCase(Locale.ROOT), values.get(0));
            }
        });
        return switch (notifications.receive(code, new InboundNotification(flat, body))) {
            case UNKNOWN_PROCESSOR -> ResponseEntity.notFound().build();
            case UNREADABLE -> ResponseEntity.badRequest().build();
            case NOT_AUTHENTIC -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            // 200 for a payment we don't know too, so the processor doesn't keep retrying.
            case ACCEPTED, UNKNOWN_PAYMENT -> ResponseEntity.ok().build();
        };
    }
}
