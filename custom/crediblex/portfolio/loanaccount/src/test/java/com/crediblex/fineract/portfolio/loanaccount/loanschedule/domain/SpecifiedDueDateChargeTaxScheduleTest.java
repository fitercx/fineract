package com.crediblex.fineract.portfolio.loanaccount.loanschedule.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.Set;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.PaymentPeriodsInOneYearCalculator;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.PrincipalInterest;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.ScheduledDateGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class SpecifiedDueDateChargeTaxScheduleTest {

    private final MonetaryCurrency currency = new MonetaryCurrency("AED", 2, 0);
    private MockedStatic<MoneyHelper> moneyHelper;

    @BeforeEach
    void setUp() {
        moneyHelper = mockStatic(MoneyHelper.class);
        moneyHelper.when(MoneyHelper::getMathContext).thenReturn(new MathContext(15, java.math.RoundingMode.HALF_UP));
        moneyHelper.when(MoneyHelper::getRoundingMode).thenReturn(java.math.RoundingMode.HALF_UP);
    }

    @AfterEach
    void tearDown() {
        moneyHelper.close();
    }

    @Test
    void specifiedDueDateVatIsChargedOnlyOnTheDueInstallment() {
        final LocalDate dueStart = LocalDate.of(2026, 11, 29);
        final LocalDate dueEnd = LocalDate.of(2026, 12, 29);
        final LocalDate laterStart = LocalDate.of(2026, 12, 29);
        final LocalDate laterEnd = LocalDate.of(2027, 1, 29);
        final LoanCharge earlyClosure = earlyClosureCharge(dueStart, dueEnd);
        final Probe generator = new Probe();
        final PrincipalInterest principalInterest = new PrincipalInterest(Money.of(currency, new BigDecimal("15598.79")),
                Money.of(currency, BigDecimal.ZERO), null);
        final Money principal = Money.of(currency, new BigDecimal("100000.00"));

        final Money dueInstallment = generator.fees(dueStart, dueEnd, earlyClosure, principalInterest, principal, true);
        final Money laterInstallment = generator.fees(laterStart, laterEnd, earlyClosure, principalInterest, principal, false);

        assertThat(dueInstallment.getAmount()).isEqualByComparingTo("1050.00");
        assertThat(laterInstallment.getAmount()).isEqualByComparingTo("0.00");
        assertThat(dueInstallment.plus(laterInstallment).getAmount()).isEqualByComparingTo("1050.00");
    }

    private LoanCharge earlyClosureCharge(final LocalDate dueStart, final LocalDate dueEnd) {
        final LoanCharge charge = mock(LoanCharge.class);
        final ChargeCalculationType calculation = mock(ChargeCalculationType.class);
        when(charge.isDueAtDisbursement()).thenReturn(false);
        when(charge.isFeeCharge()).thenReturn(true);
        when(charge.isInstalmentFee()).thenReturn(false);
        when(charge.isOverdueInstallmentCharge()).thenReturn(false);
        when(charge.isDueInPeriod(any(), any(), anyBoolean())).thenReturn(false);
        when(charge.isDueInPeriod(dueStart, dueEnd, true)).thenReturn(true);
        when(charge.getChargeCalculation()).thenReturn(calculation);
        when(calculation.isPercentageBased()).thenReturn(true);
        when(calculation.isPercentageOfAmountAndInterest()).thenReturn(false);
        when(calculation.isPercentageOfInterest()).thenReturn(false);
        when(charge.getPercentage()).thenReturn(new BigDecimal("1"));
        when(charge.hasTax()).thenReturn(true);
        when(charge.getTaxAmount()).thenReturn(new BigDecimal("50.00"));
        return charge;
    }

    private static final class Probe extends CustomCumulativeDecliningBalanceLoanScheduleGenerator {

        private Probe() {
            super(mock(ScheduledDateGenerator.class), mock(PaymentPeriodsInOneYearCalculator.class));
        }

        private Money fees(final LocalDate periodStart, final LocalDate periodEnd, final LoanCharge charge,
                final PrincipalInterest principalInterest, final Money principal, final boolean firstPeriod) {
            return cumulativeFeeChargesDueWithin(periodStart, periodEnd, Set.of(charge), principal.getCurrency(), principalInterest,
                    principal, Money.zero(principal.getCurrency()), true, firstPeriod, new MathContext(15, java.math.RoundingMode.HALF_UP));
        }
    }
}
