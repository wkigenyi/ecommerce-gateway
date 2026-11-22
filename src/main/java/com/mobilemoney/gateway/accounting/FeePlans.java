package com.mobilemoney.gateway.accounting;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.AccountMode;

/**
 * Platform fees: the default plan per account mode (configuration, {@code gateway.billing}) and per-merchant
 * overrides (table {@code merchant_fee_plans}). A fee is fixed when a payment succeeds, using the plan in force
 * then, and stored on the payment, so changing a plan never changes past fees.
 */
@Service
public class FeePlans {

    /** Upper bound for {@code percentBps}: 10%. */
    public static final int MAX_PERCENT_BPS = 1000;

    public record Plan(AccountMode mode, int percentBps, long minFee, Long maxFee) {}

    /** The plan for a merchant and mode, and whether it is the merchant's own or the platform default. */
    public record EffectivePlan(Plan plan, boolean custom, Plan platformDefault) {}

    public record Fee(long fee, long vat) {}

    private static final GatewayProperties.FeeDefaults AGGREGATOR_FALLBACK =
            new GatewayProperties.FeeDefaults(300, 0, null);
    private static final GatewayProperties.FeeDefaults DIRECT_FALLBACK =
            new GatewayProperties.FeeDefaults(50, 100, 2500L);

    private final JdbcClient jdbc;
    private final GatewayProperties props;
    private final Clock clock;

    public FeePlans(JdbcClient jdbc, GatewayProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
    }

    /** VAT on fees in basis points (0 = none). */
    public int vatRateBps() {
        return props.billing() == null ? 0 : props.billing().vatRateBps();
    }

    public Plan platformDefault(AccountMode mode) {
        GatewayProperties.Billing b = props.billing();
        GatewayProperties.FeeDefaults d = mode == AccountMode.DIRECT
                ? (b == null || b.direct() == null ? DIRECT_FALLBACK : b.direct())
                : (b == null || b.aggregator() == null ? AGGREGATOR_FALLBACK : b.aggregator());
        return new Plan(mode, d.percentBps(), d.minFee(), d.maxFee());
    }

    @Transactional(readOnly = true)
    public EffectivePlan effective(UUID merchantId, AccountMode mode) {
        Plan platform = platformDefault(mode);
        Plan own = jdbc.sql("""
                        select percent_bps, min_fee, max_fee from merchant_fee_plans
                        where merchant_id = :m and account_mode = :mode
                        """)
                .param("m", merchantId)
                .param("mode", mode.name())
                .query((rs, i) -> new Plan(mode, rs.getInt("percent_bps"), rs.getLong("min_fee"),
                        (Long) rs.getObject("max_fee")))
                .optional()
                .orElse(null);
        return own == null ? new EffectivePlan(platform, false, platform) : new EffectivePlan(own, true, platform);
    }

    @Transactional(readOnly = true)
    public List<EffectivePlan> effectiveAll(UUID merchantId) {
        List<EffectivePlan> out = new ArrayList<>();
        for (AccountMode mode : AccountMode.values()) {
            out.add(effective(merchantId, mode));
        }
        return out;
    }

    @Transactional
    public EffectivePlan setCustom(UUID merchantId, AccountMode mode, int percentBps, long minFee, Long maxFee) {
        if (percentBps < 0 || percentBps > MAX_PERCENT_BPS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "percentBps must be between 0 and " + MAX_PERCENT_BPS + " (10%)");
        }
        if (minFee < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "minFee must be 0 or more");
        }
        if (maxFee != null && maxFee < minFee) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "maxFee must be at least minFee");
        }
        jdbc.sql("""
                        insert into merchant_fee_plans (merchant_id, account_mode, percent_bps, min_fee, max_fee, updated_at)
                        values (:m, :mode, :bps, :min, :max, :now)
                        on conflict (merchant_id, account_mode) do update
                        set percent_bps = excluded.percent_bps, min_fee = excluded.min_fee,
                            max_fee = excluded.max_fee, updated_at = excluded.updated_at
                        """)
                .param("m", merchantId)
                .param("mode", mode.name())
                .param("bps", percentBps)
                .param("min", minFee)
                .param("max", maxFee)
                .param("now", Timestamp.from(clock.instant()))
                .update();
        return effective(merchantId, mode);
    }

    /** Back to the platform default. */
    @Transactional
    public EffectivePlan reset(UUID merchantId, AccountMode mode) {
        jdbc.sql("delete from merchant_fee_plans where merchant_id = :m and account_mode = :mode")
                .param("m", merchantId)
                .param("mode", mode.name())
                .update();
        return effective(merchantId, mode);
    }

    /** The fee and VAT for a successful payment of {@code amount} under the merchant's current plan. */
    public Fee feeFor(UUID merchantId, AccountMode mode, long amount) {
        return compute(effective(merchantId, mode).plan(), amount, vatRateBps());
    }

    static Fee compute(Plan plan, long amount, int vatRateBps) {
        long fee = percentOf(amount, plan.percentBps());
        fee = Math.max(fee, plan.minFee());
        if (plan.maxFee() != null) {
            fee = Math.min(fee, plan.maxFee());
        }
        // A fee larger than the payment would leave an aggregator merchant owing money for being paid.
        fee = Math.min(fee, amount);
        return new Fee(fee, percentOf(fee, vatRateBps));
    }

    /** {@code bps} basis points of {@code value}, rounded half up to a whole shilling. */
    static long percentOf(long value, int bps) {
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(bps))
                .divide(BigDecimal.valueOf(10_000), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}
