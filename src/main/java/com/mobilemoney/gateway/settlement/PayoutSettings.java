package com.mobilemoney.gateway.settlement;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.payment.NetworkRouter;
import com.mobilemoney.gateway.provider.ProviderCode;

/**
 * Where and how often an AGGREGATOR merchant is paid (table {@code merchant_payout_settings}). Only admins change
 * it, and every change is kept with who made it ({@code merchant_payout_settings_history}), since changing where
 * money goes is what a fraudster would do.
 */
@Service
public class PayoutSettings {

    public enum Method {
        BANK(PaymentChannel.BANK_TRANSFER),
        MTN_WALLET(PaymentChannel.MTN_DISBURSEMENT),
        AIRTEL_WALLET(PaymentChannel.AIRTEL_DISBURSEMENT);

        /** The Fineract payment type (and so the GL account the money leaves from). */
        public final PaymentChannel channel;

        Method(PaymentChannel channel) {
            this.channel = channel;
        }
    }

    public enum Schedule { DAILY, WEEKLY, MONTHLY }

    /**
     * {@code minimumPayout}: in force; {@code customMinimumPayout}: the merchant's own, null when the platform
     * default applies.
     */
    public record Settings(UUID merchantId, Method method, String bankName, String bankBranch, String accountName,
                           String accountNumber, String msisdn, Schedule schedule, long minimumPayout,
                           Long customMinimumPayout, Instant updatedAt, String updatedBy) {
        /** For merchant users: the account number and wallet number masked, and who changed it left out. */
        public Settings masked() {
            return new Settings(merchantId, method, bankName, bankBranch, accountName, mask(accountNumber, 4),
                    msisdn == null ? null : new Msisdn(msisdn).masked(), schedule, minimumPayout,
                    customMinimumPayout, updatedAt, null);
        }
    }

    public record Update(Method method, String bankName, String bankBranch, String accountName,
                         String accountNumber, String msisdn, Schedule schedule, Long minimumPayout) {}

    private final JdbcClient jdbc;
    private final NetworkRouter router;
    private final GatewayProperties props;
    private final JsonMapper json;
    private final Clock clock;

    public PayoutSettings(JdbcClient jdbc, NetworkRouter router, GatewayProperties props, JsonMapper json,
                          Clock clock) {
        this.jdbc = jdbc;
        this.router = router;
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    public long platformMinimum() {
        return props.settlement().minimumPayout();
    }

    public Schedule platformSchedule() {
        return Schedule.valueOf(props.settlement().defaultSchedule());
    }

    @Transactional(readOnly = true)
    public Optional<Settings> get(UUID merchantId) {
        return jdbc.sql("select * from merchant_payout_settings where merchant_id = :m")
                .param("m", merchantId)
                .query((rs, n) -> {
                    Long custom = (Long) rs.getObject("minimum_payout");
                    return new Settings(merchantId, Method.valueOf(rs.getString("method")), rs.getString("bank_name"),
                            rs.getString("bank_branch"), rs.getString("account_name"), rs.getString("account_number"),
                            rs.getString("msisdn"), Schedule.valueOf(rs.getString("schedule")),
                            custom == null ? platformMinimum() : custom, custom,
                            rs.getTimestamp("updated_at").toInstant(), rs.getString("updated_by"));
                })
                .optional();
    }

    @Transactional
    public Settings save(UUID merchantId, Update u, String by) {
        if (u.method() == null || u.accountName() == null || u.accountName().isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "method and accountName are required");
        }
        String bankName = null;
        String bankBranch = null;
        String accountNumber = null;
        String msisdn = null;
        if (u.method() == Method.BANK) {
            bankName = required(u.bankName(), "bankName is required for a bank payout");
            accountNumber = required(u.accountNumber(), "accountNumber is required for a bank payout")
                    .replace(" ", "");
            bankBranch = blankToNull(u.bankBranch());
        } else {
            Msisdn number = Msisdn.parse(required(u.msisdn(), "msisdn is required for a wallet payout"));
            ProviderCode network = u.method() == Method.MTN_WALLET ? ProviderCode.MTN : ProviderCode.AIRTEL;
            if (router.route(number, null) != network) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "msisdn must be an " + network + " number for "
                        + u.method());
            }
            msisdn = number.value();
        }
        if (u.minimumPayout() != null && u.minimumPayout() < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "minimumPayout must be 0 or more");
        }
        Schedule schedule = u.schedule() == null ? platformSchedule() : u.schedule();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.sql("""
                        insert into merchant_payout_settings (merchant_id, method, bank_name, bank_branch, account_name,
                                                              account_number, msisdn, schedule, minimum_payout,
                                                              updated_at, updated_by)
                        values (:m, :method, :bank, :branch, :name, :number, :msisdn, :schedule, :min, :now, :by)
                        on conflict (merchant_id) do update set
                            method = :method, bank_name = :bank, bank_branch = :branch, account_name = :name,
                            account_number = :number, msisdn = :msisdn, schedule = :schedule, minimum_payout = :min,
                            updated_at = :now, updated_by = :by
                        """)
                .param("m", merchantId).param("method", u.method().name()).param("bank", bankName)
                .param("branch", bankBranch).param("name", u.accountName().trim()).param("number", accountNumber)
                .param("msisdn", msisdn).param("schedule", schedule.name()).param("min", u.minimumPayout())
                .param("now", now).param("by", by)
                .update();
        Settings saved = get(merchantId).orElseThrow();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("method", saved.method());
        record.put("bankName", saved.bankName());
        record.put("bankBranch", saved.bankBranch());
        record.put("accountName", saved.accountName());
        record.put("accountNumber", saved.accountNumber());
        record.put("msisdn", saved.msisdn());
        record.put("schedule", saved.schedule());
        record.put("minimumPayout", saved.customMinimumPayout());
        jdbc.sql("""
                        insert into merchant_payout_settings_history (merchant_id, settings, changed_at, changed_by)
                        values (:m, :settings, :now, :by)
                        """)
                .param("m", merchantId).param("settings", json.writeValueAsString(record)).param("now", now)
                .param("by", by)
                .update();
        return saved;
    }

    static String mask(String s, int keep) {
        if (s == null) {
            return null;
        }
        return s.length() <= keep ? s : "•".repeat(Math.min(6, s.length() - keep)) + s.substring(s.length() - keep);
    }

    private static String required(String s, String message) {
        if (s == null || s.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, message);
        }
        return s.trim();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
