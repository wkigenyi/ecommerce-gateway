package com.mobilemoney.gateway.billing.efris;

import java.time.LocalDate;

/**
 * Fiscalises an invoice with URA's EFRIS: submits it and gets back the fiscal document number (FDN) and the
 * verification code printed on it.
 *
 * <p>Only a simulator exists ({@link SimulatedEfris}, {@code gateway.efris.mode: SIMULATED}). The real URA client
 * needs URA's EFRIS system-to-system interface specification, a registered device and the taxpayer's keys (go-live
 * inputs, with the VAT answers of Q4), and goes behind this same interface.
 */
public interface EfrisClient {

    /** What URA needs of one of our fee invoices. {@code vat} 0 until we are VAT-registered (Q4). */
    record Invoice(String number, String buyerName, String buyerTin, LocalDate issuedOn, String currency, long fee,
                   long vat, long total, String description) {}

    record Fiscalised(String fdn, String verificationCode) {}

    /** EFRIS did not fiscalise it. {@code retryable}: try again later (network, URA down). */
    class Failure extends RuntimeException {
        public final boolean retryable;

        public Failure(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }
    }

    Fiscalised submit(Invoice invoice);
}
