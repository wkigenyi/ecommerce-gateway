package com.mobilemoney.gateway.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.accounting.FeePlans.Fee;
import com.mobilemoney.gateway.accounting.FeePlans.Plan;
import com.mobilemoney.gateway.merchant.AccountMode;

class FeePlansTest {

    static final Plan DIRECT = new Plan(AccountMode.DIRECT, 50, 100, 2500L);
    static final Plan AGGREGATOR = new Plan(AccountMode.AGGREGATOR, 300, 0, null);

    @Test
    void directFeeIsHalfAPercentBetweenTheMinimumAndTheCap() {
        assertThat(FeePlans.compute(DIRECT, 300_000, 0)).isEqualTo(new Fee(1_500, 0));
        // 0.5% of 10,000 is 50: raised to the minimum.
        assertThat(FeePlans.compute(DIRECT, 10_000, 0)).isEqualTo(new Fee(100, 0));
        // 0.5% of 1,000,000 is 5,000: capped.
        assertThat(FeePlans.compute(DIRECT, 1_000_000, 0)).isEqualTo(new Fee(2_500, 0));
    }

    @Test
    void roundsHalfUpToWholeShillings() {
        // 3% of 12,345 = 370.35; of 12,350 = 370.5.
        assertThat(FeePlans.compute(AGGREGATOR, 12_345, 0).fee()).isEqualTo(370);
        assertThat(FeePlans.compute(AGGREGATOR, 12_350, 0).fee()).isEqualTo(371);
    }

    @Test
    void vatIsChargedOnTheFee() {
        // 18% of 371 = 66.78.
        assertThat(FeePlans.compute(AGGREGATOR, 12_350, 1800)).isEqualTo(new Fee(371, 67));
    }

    @Test
    void neverChargesMoreThanTheAmount() {
        assertThat(FeePlans.compute(DIRECT, 60, 1800)).isEqualTo(new Fee(60, 11));
    }

    @Test
    void aZeroPlanChargesNothing() {
        assertThat(FeePlans.compute(new Plan(AccountMode.DIRECT, 0, 0, null), 50_000, 1800)).isEqualTo(new Fee(0, 0));
    }
}
