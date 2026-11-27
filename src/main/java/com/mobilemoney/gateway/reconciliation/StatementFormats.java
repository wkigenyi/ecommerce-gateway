package com.mobilemoney.gateway.reconciliation;

import java.time.ZoneId;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * How a provider's statement export (CSV) is laid out, per provider ({@code gateway.statements.mtn},
 * {@code gateway.statements.airtel}). The real MTN and Airtel exports still have to be collected from their portals
 * (a go-live input), so each column has the canonical name by default and can be renamed here without code:
 *
 * <pre>
 * gateway.statements.mtn.columns.transaction-id: "Financial Transaction Id"
 * gateway.statements.mtn.kinds.CREDIT: "Payment received"
 * </pre>
 *
 * Canonical columns: {@code transaction_id, external_id, kind, amount, fee, occurred_at, description}. Without a
 * kind column, the sign of the amount decides: positive is CREDIT, negative DEBIT.
 *
 * @param columns    canonical column (with dashes or underscores) to the header the provider uses
 * @param kinds      kind (CREDIT, DEBIT, TRANSFER_OUT, FEE) to the word the provider uses for it
 * @param dateFormat a {@link java.time.format.DateTimeFormatter} pattern; empty for ISO dates and date-times
 * @param zone       the zone of times written without one
 */
@ConfigurationProperties("gateway.statements")
public record StatementFormats(Format mtn, Format airtel) {

    public record Format(@DefaultValue(",") String delimiter, Map<String, String> columns, Map<String, String> kinds,
                         String dateFormat, @DefaultValue("Africa/Kampala") ZoneId zone) {

        static final Format CANONICAL = new Format(",", Map.of(), Map.of(), null, ZoneId.of("Africa/Kampala"));

        /** The provider's header for a canonical column. */
        String column(String canonical) {
            if (columns != null) {
                for (Map.Entry<String, String> e : columns.entrySet()) {
                    if (e.getKey().replace('-', '_').equalsIgnoreCase(canonical)) {
                        return e.getValue();
                    }
                }
            }
            return canonical;
        }
    }

    public Format forProvider(ProviderCode provider) {
        Format f = provider == ProviderCode.MTN ? mtn : provider == ProviderCode.AIRTEL ? airtel : null;
        return f == null ? Format.CANONICAL : f;
    }
}
