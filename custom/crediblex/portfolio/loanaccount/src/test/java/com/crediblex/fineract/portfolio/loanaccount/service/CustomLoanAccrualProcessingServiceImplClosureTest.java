/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package com.crediblex.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleGeneratorFactory;
import org.apache.fineract.portfolio.loanaccount.mapper.LoanAccountingBridgeMapper;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualTransactionBusinessEventService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

class CustomLoanAccrualProcessingServiceImplClosureTest {

    private static final MonetaryCurrency CURRENCY = new MonetaryCurrency("AED", 2, 1);
    private static final MockedStatic<MoneyHelper> MONEY_HELPER = Mockito.mockStatic(MoneyHelper.class);

    private static final LocalDate OCT_01 = LocalDate.of(2026, 10, 1);
    private static final LocalDate NOV_01 = LocalDate.of(2026, 11, 1);
    private static final LocalDate DEC_01 = LocalDate.of(2026, 12, 1);
    private static final LocalDate JAN_01 = LocalDate.of(2027, 1, 1);
    private static final LocalDate CLOSURE = LocalDate.of(2026, 11, 20);

    private BackdatedClosureAccrualAlertService alertService;
    private CustomLoanAccrualProcessingServiceImpl service;
    private Loan loan;
    private List<LoanTransaction> transactions;
    private LoanRepaymentScheduleInstallment installment1;
    private LoanRepaymentScheduleInstallment installment2;
    private LoanRepaymentScheduleInstallment installment3;

    @BeforeAll
    static void initMoneyHelper() {
        MONEY_HELPER.when(MoneyHelper::getMathContext).thenReturn(new MathContext(12, RoundingMode.HALF_EVEN));
        MONEY_HELPER.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
    }

    @AfterAll
    static void closeMoneyHelper() {
        MONEY_HELPER.close();
    }

    @BeforeEach
    void setUp() {
        alertService = mock(BackdatedClosureAccrualAlertService.class);
        service = spy(new CustomLoanAccrualProcessingServiceImpl(mock(ExternalIdFactory.class), mock(BusinessEventNotifierService.class),
                mock(ConfigurationDomainService.class), mock(LoanRepositoryWrapper.class),
                mock(LoanAccrualTransactionBusinessEventService.class), mock(JournalEntryWritePlatformService.class),
                mock(LoanTransactionRepository.class), mock(LoanScheduleGeneratorFactory.class), mock(ThreadPoolTaskExecutor.class),
                mock(TransactionTemplate.class), mock(LoanAccountingBridgeMapper.class), alertService));
        doNothing().when(service).addAccruals(any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean());

        installment1 = installment(1, OCT_01, NOV_01);
        installment2 = installment(2, NOV_01, DEC_01);
        installment3 = installment(3, DEC_01, JAN_01);

        transactions = new ArrayList<>();
        loan = mock(Loan.class);
        when(loan.getLoanTransactions()).thenReturn(transactions);
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(installment1, installment2, installment3));
        when(loan.getLastLoanRepaymentScheduleInstallment()).thenReturn(installment3);
        when(loan.getCurrency()).thenReturn(CURRENCY);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        when(loan.getStatus()).thenReturn(LoanStatus.CLOSED_OBLIGATIONS_MET);
        when(loan.getClosedOnDate()).thenReturn(CLOSURE);
    }

    @Test
    void backdatedClosureReversesAccrualsAfterClosureDateAndRebuildsInstallmentsBeforeFinalAccrual() {
        final LoanTransaction oct15 = accrual(1L, LocalDate.of(2026, 10, 15), "10");
        final LoanTransaction nov10 = accrual(2L, LocalDate.of(2026, 11, 10), "20");
        final LoanTransaction onClosure = accrual(3L, CLOSURE, "5");
        final LoanTransaction nov25 = accrual(4L, LocalDate.of(2026, 11, 25), "7");
        final LoanTransaction dec05 = accrual(5L, LocalDate.of(2026, 12, 5), "9");
        when(loan.getAccruedTill()).thenReturn(LocalDate.of(2026, 12, 13));

        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(oct15.isReversed());
        assertFalse(nov10.isReversed());
        assertFalse(onClosure.isReversed(), "an accrual dated on the closure date is kept");
        assertTrue(nov25.isReversed());
        assertTrue(dec05.isReversed());
        assertAccrued(installment1, "10");
        assertAccrued(installment2, "25");
        assertAccrued(installment3, "0");
        verify(loan).setAccruedTill(CLOSURE);
        verify(service).addAccruals(eq(loan), eq(JAN_01), eq(false), eq(true), eq(false), anyBoolean());
    }

    @Test
    void closureWithNothingAfterClosureDateLeavesAccrualsAlone() {
        final LoanTransaction nov10 = accrual(1L, LocalDate.of(2026, 11, 10), "20");

        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(nov10.isReversed());
        verify(installment2, never()).updateAccrualPortion(any(), any(), any());
        verify(loan, never()).setAccruedTill(any());
        verify(service).addAccruals(eq(loan), eq(JAN_01), eq(false), eq(true), eq(false), anyBoolean());
    }

    @Test
    void overpaidLoanWithoutClosedOnDateUsesOverpaidDate() {
        when(loan.getStatus()).thenReturn(LoanStatus.OVERPAID);
        when(loan.getClosedOnDate()).thenReturn(null);
        when(loan.getOverpaidOnDate()).thenReturn(CLOSURE);
        final LoanTransaction onClosure = accrual(1L, CLOSURE, "5");
        final LoanTransaction nov21 = accrual(2L, CLOSURE.plusDays(1), "1");

        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(onClosure.isReversed());
        assertTrue(nov21.isReversed());
    }

    @Test
    void earliestOfClosedAndOverpaidDateIsTheClosureDate() {
        when(loan.getOverpaidOnDate()).thenReturn(CLOSURE.minusDays(2));
        final LoanTransaction nov19 = accrual(1L, CLOSURE.minusDays(1), "1");

        service.processAccrualsOnLoanClosure(loan, false);

        assertTrue(nov19.isReversed());
    }

    @Test
    void npaChargedOffAndProgressiveLoansAreNotTouched() {
        final LoanTransaction dec05 = accrual(1L, LocalDate.of(2026, 12, 5), "9");

        when(loan.isNpa()).thenReturn(true);
        service.processAccrualsOnLoanClosure(loan, false);
        when(loan.isNpa()).thenReturn(false);
        when(loan.isChargedOff()).thenReturn(true);
        service.processAccrualsOnLoanClosure(loan, false);
        when(loan.isChargedOff()).thenReturn(false);
        when(loan.isProgressiveSchedule()).thenReturn(true);
        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(dec05.isReversed());
    }

    @Test
    void runningTwiceIsIdempotent() {
        final LoanTransaction nov10 = accrual(1L, LocalDate.of(2026, 11, 10), "20");
        final LoanTransaction dec05 = accrual(2L, LocalDate.of(2026, 12, 5), "9");

        service.processAccrualsOnLoanClosure(loan, false);
        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(nov10.isReversed());
        assertTrue(dec05.isReversed());
        verify(dec05).reverse();
    }

    @Test
    void loan5536RepaymentOn30NovValueDated27NovReversesOnly28To30NovAccruals() {
        final LocalDate nov27 = LocalDate.of(2026, 11, 27);
        when(loan.getId()).thenReturn(5536L);
        when(loan.getClosedOnDate()).thenReturn(nov27);
        when(loan.getAccruedTill()).thenReturn(LocalDate.of(2026, 11, 30));
        final LoanTransaction nov26 = accrual(72982L, LocalDate.of(2026, 11, 26), "258.04");
        final LoanTransaction nov27Accrual = accrual(73326L, nov27, "258.04");
        final LoanTransaction nov28 = accrual(73666L, LocalDate.of(2026, 11, 28), "258.04");
        final LoanTransaction nov29 = accrual(74002L, LocalDate.of(2026, 11, 29), "258.04");
        final LoanTransaction nov30 = accrual(74337L, LocalDate.of(2026, 11, 30), "258.04");

        service.processAccrualsOnLoanClosure(loan, false);

        assertFalse(nov26.isReversed());
        assertFalse(nov27Accrual.isReversed());
        assertTrue(nov28.isReversed());
        assertTrue(nov29.isReversed());
        assertTrue(nov30.isReversed());
        verify(loan).setAccruedTill(nov27);
        verify(alertService).recordSummedReversals(5536L, nov27, List.of(73666L, 74002L, 74337L));
    }

    @Test
    void nothingIsRecordedForFinanceWhenNoAccrualIsReversed() {
        accrual(1L, LocalDate.of(2026, 11, 10), "20");

        service.processAccrualsOnLoanClosure(loan, false);

        verify(alertService, never()).recordSummedReversals(any(), any(), any());
    }

    private LoanTransaction accrual(final long id, final LocalDate date, final String interest) {
        final LoanTransaction transaction = mock(LoanTransaction.class);
        final AtomicBoolean reversed = new AtomicBoolean(false);
        when(transaction.getId()).thenReturn(id);
        when(transaction.getTransactionDate()).thenReturn(date);
        when(transaction.isAccrual()).thenReturn(true);
        when(transaction.isNotReversed()).thenAnswer(invocation -> !reversed.get());
        when(transaction.isReversed()).thenAnswer(invocation -> reversed.get());
        doAnswer(invocation -> {
            reversed.set(true);
            return null;
        }).when(transaction).reverse();
        final Money interestPortion = Money.of(CURRENCY, new BigDecimal(interest));
        final Money zero = Money.zero(CURRENCY);
        when(transaction.getInterestPortion(CURRENCY)).thenReturn(interestPortion);
        when(transaction.getFeeChargesPortion(CURRENCY)).thenReturn(zero);
        when(transaction.getPenaltyChargesPortion(CURRENCY)).thenReturn(zero);
        transactions.add(transaction);
        return transaction;
    }

    private static LoanRepaymentScheduleInstallment installment(final int number, final LocalDate from, final LocalDate due) {
        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        when(installment.getInstallmentNumber()).thenReturn(number);
        when(installment.getFromDate()).thenReturn(from);
        when(installment.getDueDate()).thenReturn(due);
        return installment;
    }

    private static void assertAccrued(final LoanRepaymentScheduleInstallment installment, final String expectedInterest) {
        final ArgumentCaptor<Money> interest = ArgumentCaptor.forClass(Money.class);
        verify(installment).updateAccrualPortion(interest.capture(), any(), any());
        assertEquals(0, new BigDecimal(expectedInterest).compareTo(interest.getValue().getAmount()));
    }
}
