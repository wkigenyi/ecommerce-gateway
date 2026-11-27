package com.mobilemoney.gateway.accounting;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * How long a merchant's card money is held before it can be paid out (docs/accounting-design.md 10.7): the
 * platform's terms ({@code gateway.cards.*}) unless an admin set the merchant's own (table
 * {@code merchant_card_terms}).
 *
 * <ul>
 *   <li>{@code holdbackDays}: the card money of the last this many days, today included, stays in full.</li>
 *   <li>{@code reserveBps} of the card money of the last {@code reserveDays} stays as a reserve against
 *       chargebacks.</li>
 * </ul>
 * Changing the terms changes what is held from the next release on; nothing already released comes back.
 */
@Service
public class CardTerms {

    public static final int MIN_HOLDBACK_DAYS = 1;
    public static final int MAX_HOLDBACK_DAYS = 60;
    public static final int MAX_RESERVE_BPS = 5000;
    public static final int MAX_RESERVE_DAYS = 365;

    public record Terms(int holdbackDays, int reserveBps, int reserveDays) {}

    /** The terms in force, whether they are the merchant's own, and the platform's. */
    public record EffectiveTerms(Terms terms, boolean custom, Terms platformDefault) {}

    private final JdbcClient jdbc;
    private final GatewayProperties props;
    private final Clock clock;

    public CardTerms(JdbcClient jdbc, GatewayProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
    }

    public Terms platformDefault() {
        GatewayProperties.Cards c = props.cardSettings();
        return new Terms(Math.max(MIN_HOLDBACK_DAYS, c.holdbackDays()), c.reserveBps(), c.reserveDays());
    }

    @Transactional(readOnly = true)
    public EffectiveTerms effective(UUID merchantId) {
        Terms platform = platformDefault();
        Terms own = jdbc.sql("""
                        select holdback_days, reserve_bps, reserve_days from merchant_card_terms where merchant_id = :m
                        """)
                .param("m", merchantId)
                .query((rs, n) -> new Terms(rs.getInt("holdback_days"), rs.getInt("reserve_bps"),
                        rs.getInt("reserve_days")))
                .optional().orElse(null);
        return own == null ? new EffectiveTerms(platform, false, platform) : new EffectiveTerms(own, true, platform);
    }

    @Transactional
    public EffectiveTerms setCustom(UUID merchantId, Terms t) {
        if (t.holdbackDays() < MIN_HOLDBACK_DAYS || t.holdbackDays() > MAX_HOLDBACK_DAYS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "holdbackDays must be between " + MIN_HOLDBACK_DAYS
                    + " and " + MAX_HOLDBACK_DAYS);
        }
        if (t.reserveBps() < 0 || t.reserveBps() > MAX_RESERVE_BPS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "reserveBps must be between 0 and " + MAX_RESERVE_BPS
                    + " (50%)");
        }
        if (t.reserveDays() < 0 || t.reserveDays() > MAX_RESERVE_DAYS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "reserveDays must be between 0 and " + MAX_RESERVE_DAYS);
        }
        jdbc.sql("""
                        insert into merchant_card_terms (merchant_id, holdback_days, reserve_bps, reserve_days, updated_at)
                        values (:m, :h, :r, :d, :now)
                        on conflict (merchant_id) do update
                        set holdback_days = excluded.holdback_days, reserve_bps = excluded.reserve_bps,
                            reserve_days = excluded.reserve_days, updated_at = excluded.updated_at
                        """)
                .param("m", merchantId).param("h", t.holdbackDays()).param("r", t.reserveBps())
                .param("d", t.reserveDays()).param("now", Timestamp.from(clock.instant()))
                .update();
        return effective(merchantId);
    }

    /** Back to the platform's terms. */
    @Transactional
    public EffectiveTerms reset(UUID merchantId) {
        jdbc.sql("delete from merchant_card_terms where merchant_id = :m").param("m", merchantId).update();
        return effective(merchantId);
    }
}
