package com.mobilemoney.gateway.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.accounting.AccountingEntries.Kind;
import com.mobilemoney.gateway.accounting.BookingLines.Match;
import com.mobilemoney.gateway.accounting.BookingLines.Unlinked;
import com.mobilemoney.gateway.accounting.fineract.FineractAccounts.Transaction;

/** Finding a booking's fee and VAT among its account's lines: exactly, or not at all. */
class BookingLinesTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 22);

    @Test
    void feeAndVatComeRightAfterTheDeposit() {
        var lines = List.of(deposit(10), charge(11, 240), charge(12, 43), deposit(13), charge(14, 240), charge(15, 43));

        assertThat(BookingLines.match(payments(10, 240, 43), lines, Set.of(10L, 13L))).contains(new Match(11L, 12L));
        assertThat(BookingLines.match(payments(13, 240, 43), lines, Set.of(10L, 13L))).contains(new Match(14L, 15L));
        assertThat(BookingLines.match(payments(10, 240, 0), lines, Set.of())).contains(new Match(11L, null));
    }

    @Test
    void aFeeOnlyBookingsFeeComesRightBeforeItsVat() {
        var lines = List.of(charge(20, 250), charge(21, 45), charge(22, 250), charge(23, 45));

        assertThat(BookingLines.match(feeOnly(23, 250, 45), lines, Set.of(21L, 23L))).contains(new Match(22L, 23L));
    }

    @Test
    void nothingIsGuessed() {
        // Another amount, another day, another kind of line in between, already another booking's, or not there.
        assertThat(BookingLines.match(payments(10, 240, 0), List.of(deposit(10), charge(11, 241)), Set.of())).isEmpty();
        assertThat(BookingLines.match(payments(10, 240, 0),
                List.of(deposit(10), line(11, "Pay Charge", -240, DAY.plusDays(1))), Set.of())).isEmpty();
        assertThat(BookingLines.match(payments(10, 240, 0),
                List.of(deposit(10), line(11, "Withdrawal", -240, DAY), charge(12, 240)), Set.of())).isEmpty();
        assertThat(BookingLines.match(payments(10, 240, 0), List.of(deposit(10), charge(11, 240)), Set.of(11L)))
                .isEmpty();
        assertThat(BookingLines.match(payments(10, 240, 0), List.of(deposit(10)), Set.of())).isEmpty();
        assertThat(BookingLines.match(payments(99, 240, 0), List.of(deposit(10), charge(11, 240)), Set.of())).isEmpty();
        assertThat(BookingLines.match(feeOnly(21, 250, 45), List.of(charge(21, 45)), Set.of())).isEmpty();
    }

    @Test
    void aReferenceASpreadsheetWouldRunIsText() {
        assertThat(BookingDetails.csvText("=HYPERLINK(\"x\")")).isEqualTo("\"'=HYPERLINK(\"\"x\"\")\"");
        assertThat(BookingDetails.csvText("order-1,2")).isEqualTo("\"order-1,2\"");
        assertThat(BookingDetails.csvText("order-1")).isEqualTo("order-1");
        assertThat(BookingDetails.csvText(null)).isEmpty();
    }

    private static Unlinked payments(long tx, long fee, long vat) {
        return new Unlinked(1, Kind.AGGREGATOR_PAYMENT, fee, vat, tx, null, null);
    }

    private static Unlinked feeOnly(long tx, long fee, long vat) {
        return new Unlinked(1, Kind.DIRECT_PAYMENT_FEE, fee, vat, tx, null, tx);
    }

    private static Transaction deposit(long id) {
        return line(id, "Deposit", 8_000, DAY);
    }

    private static Transaction charge(long id, long amount) {
        return line(id, "Pay Charge", -amount, DAY);
    }

    private static Transaction line(long id, String type, long amount, LocalDate date) {
        return new Transaction(id, date, type, amount, 0, null, null, null, false);
    }
}
