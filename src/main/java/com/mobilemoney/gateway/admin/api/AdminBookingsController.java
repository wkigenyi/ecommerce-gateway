package com.mobilemoney.gateway.admin.api;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.accounting.BookingDetails;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Bookings in Fineract and the payments behind each: what a line on a merchant's Fineract account stands for. Also
 * under {@code /api/ui/admin}.
 */
@RestController
@RequestMapping({"/api/admin/bookings", "/api/ui/admin/bookings"})
class AdminBookingsController {

    private static final int MAX_PAGE_SIZE = 200;

    record Hits(List<BookingDetails.Hit> items) {}

    record PaymentPage(List<BookingDetails.Payment> items, int page, int size, long total) {}

    private final BookingDetails bookings;

    AdminBookingsController(BookingDetails bookings) {
        this.bookings = bookings;
    }

    /** {@code q}: a booking key (the external id in Fineract) or a Fineract transaction id. No match: no items. */
    @GetMapping
    Hits search(@RequestParam String q) {
        if (q.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "q must be a booking key or a Fineract transaction id");
        }
        return new Hits(bookings.search(q));
    }

    @GetMapping("/{key}")
    BookingDetails.Detail get(@PathVariable String key) {
        return bookings.byKey(key);
    }

    @GetMapping("/{key}/payments")
    PaymentPage payments(@PathVariable String key, @RequestParam(defaultValue = "0") int page,
                         @RequestParam(defaultValue = "50") int size) {
        int p = Math.max(page, 0);
        int s = Math.clamp(size, 1, MAX_PAGE_SIZE);
        long total = bookings.byKey(key).payments();
        return new PaymentPage(bookings.payments(key, Math.multiplyExact(p, s), s), p, s, total);
    }

    @GetMapping("/{key}/payments.csv")
    ResponseEntity<String> csv(@PathVariable String key) {
        String body = bookings.csv(key); // 404 for an unknown key, before it is used in a header
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + key + ".csv\"")
                .body(body);
    }
}
