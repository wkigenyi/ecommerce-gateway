package com.mobilemoney.gateway.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.mobilemoney.gateway.settlement.PayoutSettings.Schedule;

class PayoutScheduleTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 22);

    @Test
    void neverPaidIsAlwaysDue() {
        for (Schedule s : Schedule.values()) {
            assertThat(SettlementBatches.due(s, null, TODAY)).isTrue();
        }
    }

    @Test
    void dailyIsDueOncePerDay() {
        assertThat(SettlementBatches.due(Schedule.DAILY, TODAY, TODAY)).isFalse();
        assertThat(SettlementBatches.due(Schedule.DAILY, TODAY.minusDays(1), TODAY)).isTrue();
    }

    @Test
    void weeklyIsDueSevenDaysAfterTheLastPayout() {
        assertThat(SettlementBatches.due(Schedule.WEEKLY, TODAY.minusDays(6), TODAY)).isFalse();
        assertThat(SettlementBatches.due(Schedule.WEEKLY, TODAY.minusDays(7), TODAY)).isTrue();
    }

    @Test
    void monthlyIsDueOncePerCalendarMonth() {
        assertThat(SettlementBatches.due(Schedule.MONTHLY, LocalDate.of(2026, 11, 1), TODAY)).isFalse();
        assertThat(SettlementBatches.due(Schedule.MONTHLY, LocalDate.of(2026, 10, 31), TODAY)).isTrue();
    }

    @Test
    void accountNumbersAreMaskedToTheirLastFour() {
        assertThat(PayoutSettings.mask("903001234567", 4)).isEqualTo("••••••4567");
        assertThat(PayoutSettings.mask("1234", 4)).isEqualTo("1234");
        assertThat(PayoutSettings.mask(null, 4)).isNull();
    }
}
