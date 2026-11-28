package com.mobilemoney.gateway.billing.efris;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Stands in for URA's EFRIS until the real client exists ({@code gateway.efris.mode: SIMULATED}): every invoice is
 * "fiscalised" at once, with an FDN and verification code that say they are simulated. Never for production: the
 * numbers mean nothing to URA.
 */
@Component
@ConditionalOnProperty(name = "gateway.efris.mode", havingValue = "SIMULATED")
public class SimulatedEfris implements EfrisClient {

    private static final Logger log = LoggerFactory.getLogger(SimulatedEfris.class);

    public SimulatedEfris() {
        log.warn("EFRIS is SIMULATED: invoices get made-up fiscal numbers. Never use this in production.");
    }

    @Override
    public Fiscalised submit(Invoice invoice) {
        if (invoice.total() <= 0) {
            throw new Failure("EFRIS refuses an invoice of nothing", false);
        }
        String hash = sha(invoice.number() + ":" + invoice.total());
        return new Fiscalised("SIM-" + hash.substring(0, 12).toUpperCase(), "SIM" + hash.substring(12, 22).toUpperCase());
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
