package com.crediblex.fineract.portfolio.loc.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditBlockedException;
import com.crediblex.fineract.portfolio.loc.service.LineOfCreditFacilityStatusRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.client.domain.Client;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LineOfCreditFacilityStatusRulesTest {

    private static final BigDecimal APPROVED_LIMIT = new BigDecimal("10000");
    private static final BigDecimal APPROVED_FACILITY = new BigDecimal("10000");
    private static final BigDecimal UTILIZATION = new BigDecimal("2500");
    private static final BigDecimal HEADROOM = new BigDecimal("7500");

    private LineOfCredit facility;

    @BeforeEach
    void setUp() {
        facility = activeFacility();
    }

    @Test
    void blockedFacilityRejectsDrawdownsAndKeepsApprovedLimit() {
        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.BLOCKED);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.BLOCKED);
        assertThat(facility.getMaximumAmount()).isEqualByComparingTo(APPROVED_LIMIT);
        assertThat(facility.getApprovedCreditFacilityAmount()).isEqualByComparingTo(APPROVED_FACILITY);
        assertThat(facility.getSummary().getConsumedAmount()).isEqualByComparingTo(UTILIZATION);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance("BLOCKED", HEADROOM)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(facility.canDrawDown(LocalDate.of(2026, 6, 1))).isFalse();
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertDrawdownAllowed(facility))
                .isInstanceOf(LineOfCreditBlockedException.class);
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertLimitChangeAllowed(facility))
                .isInstanceOf(PlatformApiDataValidationException.class);
    }

    @Test
    void repaymentWhileBlockedKeepsDisplayedAvailableAtZeroAndUnblockRestoresHeadroom() {
        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.BLOCKED);
        facility.getSummary().setConsumedAmount(new BigDecimal("1500"));
        facility.getSummary().setAvailableBalance(new BigDecimal("8500"));

        assertThat(facility.getApprovedCreditFacilityAmount()).isEqualByComparingTo(APPROVED_FACILITY);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(facility.getSummary().getConsumedAmount()).isEqualByComparingTo("1500");

        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.ACTIVE);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.ACTIVE);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo("8500");
        assertThat(facility.canDrawDown(LocalDate.of(2026, 6, 1))).isTrue();
    }

    @Test
    void reasonIsRequired() {
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertReason("  ")).isInstanceOf(PlatformApiDataValidationException.class);
    }

    private static LineOfCredit activeFacility() {
        final Client client = mock(Client.class);
        lenient().when(client.getId()).thenReturn(9L);
        final LineOfCreditSummary summary = new LineOfCreditSummary();
        summary.setConsumedAmount(UTILIZATION);
        summary.setAvailableBalance(HEADROOM);
        summary.setBlockedAmount(BigDecimal.ZERO);
        final LineOfCredit lineOfCredit = new LineOfCredit();
        lineOfCredit.setId(5L);
        lineOfCredit.setClient(client);
        lineOfCredit.setExternalId("LOC-5");
        lineOfCredit.setStatus(LocStatus.ACTIVE);
        lineOfCredit.setMaximumAmount(APPROVED_LIMIT);
        lineOfCredit.setApprovedCreditFacilityAmount(APPROVED_FACILITY);
        lineOfCredit.setSummary(summary);
        lineOfCredit.setEndDate(LocalDate.of(2027, 1, 1));
        lineOfCredit.getLineOfCreditStateChange().setActivateOnDate(LocalDate.of(2026, 1, 1));
        return lineOfCredit;
    }
}
