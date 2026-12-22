package com.crediblex.fineract.portfolio.loanaccount.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSummary;
import org.junit.jupiter.api.Test;

class EarlyFullSettlementAsForeclosureTest {

    @Test
    void dateBeforeLastDueIsEarlyCloseWindow() {
        final Loan loan = loanWithSchedule(LocalDate.of(2027, 3, 21), LocalDate.of(2027, 3, 21), new BigDecimal("12000.00"));
        assertTrue(EarlyFullSettlementAsForeclosure.isBeforeContractualCloseDate(loan, LocalDate.of(2026, 12, 22)));
        assertFalse(EarlyFullSettlementAsForeclosure.isBeforeContractualCloseDate(loan, LocalDate.of(2027, 3, 21)));
    }

    @Test
    void currentEmiDoesNotAttemptEarlyFullSettlement() {
        final Loan loan = loanWithSchedule(LocalDate.of(2027, 3, 21), LocalDate.of(2027, 3, 21), new BigDecimal("12000.00"));
        assertFalse(EarlyFullSettlementAsForeclosure.amountAttemptsEarlyFullSettlement(loan, new BigDecimal("4120.60"),
                new BigDecimal("12120.00")));
    }

    @Test
    void remainingPrincipalOrForeclosureQuoteAttemptsEarlyFullSettlement() {
        final Loan loan = loanWithSchedule(LocalDate.of(2027, 3, 21), LocalDate.of(2027, 3, 21), new BigDecimal("12000.00"));
        assertTrue(EarlyFullSettlementAsForeclosure.amountAttemptsEarlyFullSettlement(loan, new BigDecimal("12000.00"),
                new BigDecimal("12120.00")));
        assertTrue(EarlyFullSettlementAsForeclosure.amountAttemptsEarlyFullSettlement(loan, new BigDecimal("12180.00"),
                new BigDecimal("12120.00")));
        assertTrue(EarlyFullSettlementAsForeclosure.amountCoversForeclosureQuote(new BigDecimal("12120.00"),
                new BigDecimal("12120.00")));
        assertFalse(EarlyFullSettlementAsForeclosure.amountCoversForeclosureQuote(new BigDecimal("12000.00"),
                new BigDecimal("12120.00")));
    }

    private static Loan loanWithSchedule(final LocalDate dueDate, final LocalDate maturityDate, final BigDecimal principal) {
        final Loan loan = mock(Loan.class);
        final LoanSummary summary = mock(LoanSummary.class);
        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        when(loan.getSummary()).thenReturn(summary);
        when(summary.getTotalPrincipalOutstanding()).thenReturn(principal);
        when(loan.getMaturityDate()).thenReturn(maturityDate);
        when(installment.isDownPayment()).thenReturn(false);
        when(installment.isAdditional()).thenReturn(false);
        when(installment.isRecalculatedInterestComponent()).thenReturn(false);
        when(installment.isNotFullyPaidOff()).thenReturn(true);
        when(installment.getDueDate()).thenReturn(dueDate);
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(installment));
        return loan;
    }
}
