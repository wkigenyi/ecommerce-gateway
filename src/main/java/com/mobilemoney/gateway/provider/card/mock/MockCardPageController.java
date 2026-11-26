package com.mobilemoney.gateway.provider.card.mock;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.provider.card.HostedPaymentRequest;
import com.mobilemoney.gateway.provider.card.mock.MockCardProcessor.Notify;
import com.mobilemoney.gateway.provider.card.mock.MockCardProcessor.Outcome;
import com.mobilemoney.gateway.provider.card.mock.MockCardProcessor.TestCard;

/**
 * The mock card processor's stand-in for a hosted payment page. A simulator, not product UI: the tester picks
 * what the payer does. It has no card fields and takes no card details.
 *
 * <ul>
 *   <li>{@code GET  /mock/cards/pay/{id}}: the page.</li>
 *   <li>{@code POST /mock/cards/pay/{id}} with {@code outcome} (and optionally {@code card}, {@code notify}): the
 *       payer chooses. Answers 303 to the return URL, as a processor would. The page's buttons post here, and so
 *       can curl.</li>
 *   <li>{@code POST /mock/cards/pay/{id}/notify}: send the notification again now (a duplicate, or a late one).</li>
 * </ul>
 */
@RestController
@RequestMapping(MockCardPageController.PATH)
@ConditionalOnProperty(name = "gateway.providers.mock.enabled", havingValue = "true")
class MockCardPageController {

    static final String PATH = "/mock/cards/pay";

    private final MockCardProcessor processor;

    MockCardPageController(MockCardProcessor processor) {
        this.processor = processor;
    }

    @GetMapping(path = "/{id}", produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> page(@PathVariable String id) {
        return processor.page(id)
                .map(txn -> ResponseEntity.ok(txn.outcome() == null ? form(txn.request()) : done(txn.request())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(shell("Not found",
                        "<p>This test payment page does not exist. The simulator forgets its payments when the "
                                + "gateway restarts.</p>")));
    }

    @PostMapping("/{id}")
    ResponseEntity<String> complete(@PathVariable String id, @RequestParam String outcome,
                                    @RequestParam(defaultValue = "VISA") String card,
                                    @RequestParam(defaultValue = "ONCE") String notify) {
        if (processor.page(id).isEmpty()) {
            return text(HttpStatus.NOT_FOUND, "No such hosted payment");
        }
        Outcome o;
        TestCard c;
        Notify n;
        try {
            o = Outcome.valueOf(outcome.trim().toUpperCase());
            c = TestCard.valueOf(card.trim().toUpperCase());
            n = Notify.valueOf(notify.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return text(HttpStatus.BAD_REQUEST, "outcome is one of APPROVE, DECLINE, INSUFFICIENT_FUNDS, FAIL_3DS, "
                    + "WRONG_AMOUNT, ABANDON; card is VISA or MASTERCARD; notify is ONCE, TWICE or NEVER");
        }
        Optional<String> next = processor.complete(id, o, c, n);
        return next.map(url -> ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(url))
                        .contentType(MediaType.TEXT_PLAIN).body(o + ": back to " + url + "\n"))
                .orElseGet(() -> text(HttpStatus.CONFLICT, "This hosted payment was already completed"));
    }

    @PostMapping("/{id}/notify")
    ResponseEntity<String> notifyAgain(@PathVariable String id) {
        if (processor.page(id).isEmpty()) {
            return text(HttpStatus.NOT_FOUND, "No such hosted payment");
        }
        return processor.notifyNow(id) ? text(HttpStatus.ACCEPTED, "Notification sent")
                : text(HttpStatus.CONFLICT, "Nothing to notify: the payer has not chosen yet");
    }

    private static ResponseEntity<String> text(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(message + "\n");
    }

    private static String form(HostedPaymentRequest r) {
        return shell("Test card payment", String.format(Locale.ENGLISH, """
                <p class="amount">%s %,d</p>
                <p>%s%s</p>
                <p>Choose what the payer does. No card details are taken, and no money moves.</p>
                <form method="post">
                  <button name="outcome" value="APPROVE">Approve (Visa &bull;&bull;&bull;&bull; 4242)</button>
                  <button name="outcome" value="APPROVE" formaction="?card=MASTERCARD">Approve (Mastercard &bull;&bull;&bull;&bull; 4444)</button>
                  <button name="outcome" value="DECLINE">Decline</button>
                  <button name="outcome" value="INSUFFICIENT_FUNDS">Insufficient funds</button>
                  <button name="outcome" value="FAIL_3DS">Fail 3-D Secure</button>
                  <button name="outcome" value="ABANDON" class="quiet">Walk away without paying</button>
                </form>
                """, esc(r.currency()), r.amount(), esc(r.merchantName()),
                r.description() == null ? "" : " &middot; " + esc(r.description())));
    }

    private static String done(HostedPaymentRequest r) {
        return shell("Test card payment", "<p>This test payment has already been completed.</p>"
                + "<p><a href=\"" + esc(r.returnUrl()) + "\">Back to the shop's page</a></p>");
    }

    private static String shell(String title, String body) {
        return """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta name="robots" content="noindex">
                <title>%s (simulator)</title>
                <style>
                  body { font-family: system-ui, sans-serif; max-width: 26rem; margin: 2rem auto; padding: 0 1rem; }
                  .banner { background: #fde68a; color: #1f2937; padding: .5rem .75rem; border-radius: .375rem; }
                  .amount { font-size: 1.75rem; font-weight: 600; margin: 1rem 0 .25rem; }
                  button { display: block; width: 100%%; margin: .5rem 0; padding: .75rem; font-size: 1rem; }
                  .quiet { background: none; border: 0; text-decoration: underline; }
                </style></head>
                <body>
                <p class="banner">Mock card processor. A simulator for TEST payments.</p>
                %s
                </body></html>
                """.formatted(esc(title), body);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
