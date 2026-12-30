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
package com.crediblex.fineract.accounting.journalentry.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.accounting.journalentry.journalentry.CustomLoanDTO;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.apache.fineract.accounting.common.AccountingConstants.AccrualAccountsForLoan;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.loanaccount.data.LoanTransactionEnumData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Amounts are the ones on finance's Invoice Financing sheet. */
class CustomAccrualBasedAccountingProcessorForLoanInvoiceFinancingTest {

    private static final Long LOAN_ID = 42L;
    private static final Long PRODUCT_ID = 7L;
    private static final String CURRENCY = "AED";
    private static final String TRANSACTION_ID = "928018";
    private static final LocalDate DATE = LocalDate.of(2025, 5, 15);
    private static final BigDecimal PRINCIPAL = new BigDecimal("50400.00");
    private static final BigDecimal INTEREST = new BigDecimal("2609.75");
    private static final BigDecimal LPI = new BigDecimal("207.12");

    private static final int INTEREST_RECEIVABLE = AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue();
    private static final int INTEREST_INCOME = AccrualAccountsForLoan.INTEREST_ON_LOANS.getValue();
    private static final int DEFERRED_INCOME = AccrualAccountsForLoan.DEFERRED_INCOME.getValue();

    private AccountingProcessorHelper helper;
    private LOCAccountingHelper locAccountingHelper;
    private CustomAccrualBasedAccountingProcessorForLoan processor;
    private Office office;
    private LoanTransactionEnumData type;
    private final GLAccount loanPayable = mock(GLAccount.class);
    private final GLAccount clearing = mock(GLAccount.class);
    private final GLAccount portfolio = mock(GLAccount.class);
    private final GLAccount interestReceivable = mock(GLAccount.class);
    private final GLAccount interestIncome = mock(GLAccount.class);
    private final GLAccount lpiIncome = mock(GLAccount.class);
    private final GLAccount overdueReceivable = mock(GLAccount.class);

    @BeforeEach
    void setUp() throws Exception {
        helper = mock(AccountingProcessorHelper.class);
        locAccountingHelper = mock(LOCAccountingHelper.class);
        GLAccountRepository glAccountRepository = mock(GLAccountRepository.class);
        processor = new CustomAccrualBasedAccountingProcessorForLoan(helper, mock(JournalEntryWritePlatformService.class));
        inject("locAccountingHelper", locAccountingHelper);
        inject("glAccountRepository", glAccountRepository);
        office = mock(Office.class);
        type = mock(LoanTransactionEnumData.class);

        when(locAccountingHelper.isInvoiceFinancingLocLoan(LOAN_ID)).thenReturn(true);
        when(locAccountingHelper.isLOCReceivableLoanProduct(PRODUCT_ID)).thenReturn(true);
        when(locAccountingHelper.getReceivableLOCGLAccount()).thenReturn(loanPayable);
        when(locAccountingHelper.getReceivableLOCLPIIncomeGLAccount()).thenReturn(lpiIncome);
        when(locAccountingHelper.getOverdueInterestReceivableGLAccount()).thenReturn(overdueReceivable);
        when(locAccountingHelper.getInvoiceFinancingInterestIncomeGLAccount()).thenReturn(interestIncome);
        when(glAccountRepository.findOneByGlCode("200080")).thenReturn(Optional.of(clearing));
        when(helper.getLinkedGLAccountForLoanProduct(eq(PRODUCT_ID), eq(AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue()), any()))
                .thenReturn(portfolio);
        when(helper.getLinkedGLAccountForLoanProduct(eq(PRODUCT_ID), eq(INTEREST_RECEIVABLE), any())).thenReturn(interestReceivable);
    }

    @Test
    void disbursalPostsPrincipalOnly() {
        LoanTransactionDTO disbursal = transaction(PRINCIPAL, null, null, null);

        processor.createJournalEntriesForDisbursements(loan(), disbursal, office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue(), PRODUCT_ID, null,
                LOAN_ID, TRANSACTION_ID, DATE, PRINCIPAL);
        verifyCredit(loanPayable, PRINCIPAL);
        verify(helper, never()).createDebitJournalEntryForLoan(any(), anyString(), eq(INTEREST_RECEIVABLE), anyLong(), any(), anyLong(),
                anyString(), any(), any());
        verifyDeferredIncomeUntouched();
    }

    @Test
    void receivableDisbursalStillDefersInterestUpfront() {
        when(locAccountingHelper.isInvoiceFinancingLocLoan(LOAN_ID)).thenReturn(false);
        LoanTransactionDTO disbursal = transaction(PRINCIPAL, null, null, null);

        processor.createJournalEntriesForDisbursements(loan(), disbursal, office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, INTEREST_RECEIVABLE, PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DATE, INTEREST);
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, DEFERRED_INCOME, PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID, DATE,
                INTEREST);
    }

    @Test
    void accrualDebitsInterestReceivable() {
        BigDecimal accrued = new BigDecimal("405.96");

        processor.createJournalEntriesForAccruals(loan(), transaction(accrued, null, accrued, null), office);

        verifyDebit(interestReceivable, accrued);
        verifyCredit(interestIncome, accrued);
        verify(helper, never()).createJournalEntriesForLoan(any(), anyString(), eq(INTEREST_RECEIVABLE), eq(INTEREST_INCOME), anyLong(),
                any(), anyLong(), anyString(), any(), any());
        verifyDeferredIncomeUntouched();
    }

    @Test
    void accrualAdjustmentSwapsTheAccrualEntry() {
        BigDecimal accrued = new BigDecimal("405.96");
        when(type.isAccrualAdjustment()).thenReturn(true);

        processor.createJournalEntriesForAccruals(loan(), transaction(accrued, null, accrued, null), office);

        verifyDebit(interestIncome, accrued);
        verifyCredit(interestReceivable, accrued);
        verify(helper, never()).createJournalEntriesForLoan(any(), anyString(), eq(INTEREST_INCOME), eq(INTEREST_RECEIVABLE), anyLong(),
                any(), anyLong(), anyString(), any(), any());
    }

    @Test
    void missingInterestIncomeGlFailsInsteadOfUsingTheProductMapping() {
        when(locAccountingHelper.getInvoiceFinancingInterestIncomeGLAccount()).thenReturn(null);
        LoanTransactionDTO accrual = transaction(INTEREST, null, INTEREST, null);

        assertThrows(GeneralPlatformDomainRuleException.class,
                () -> processor.createJournalEntriesForAccruals(loan(), accrual, office));
        verify(helper, never()).createJournalEntriesForLoan(any(), anyString(), eq(INTEREST_RECEIVABLE), eq(INTEREST_INCOME), anyLong(),
                any(), anyLong(), anyString(), any(), any());
        verifyNotPosted(interestReceivable);
        verifyNotPosted(interestIncome);
    }

    @Test
    void receivableAccrualStillReleasesDeferredIncome() {
        when(locAccountingHelper.isInvoiceFinancingLocLoan(LOAN_ID)).thenReturn(false);

        processor.createJournalEntriesForAccruals(loan(), transaction(INTEREST, null, INTEREST, null), office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, DEFERRED_INCOME, PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID, DATE,
                INTEREST);
    }

    @Test
    void normalClosureSettlesPrincipalAndInterest() {
        repay(transaction(new BigDecimal("53009.75"), PRINCIPAL, INTEREST, null));

        verifyDebit(clearing, new BigDecimal("53009.75"));
        verifyCredit(portfolio, PRINCIPAL);
        verifyCredit(interestReceivable, INTEREST);
        verifyNotPosted(overdueReceivable);
        verifyDeferredIncomeUntouched();
    }

    @Test
    void lateClosureAlsoPostsLpiIncomeAndTheOverdueReceivablePair() {
        repay(transaction(new BigDecimal("53216.87"), PRINCIPAL, INTEREST, LPI));

        verifyDebit(clearing, new BigDecimal("53216.87"));
        verifyCredit(portfolio, PRINCIPAL);
        verifyCredit(interestReceivable, INTEREST);
        verifyCredit(lpiIncome, LPI);
        verifyDebit(overdueReceivable, LPI);
        verifyCredit(overdueReceivable, LPI);
        verifyDeferredIncomeUntouched();
    }

    @Test
    void receivableLateClosureDoesNotPostTheOverdueReceivablePair() {
        when(locAccountingHelper.isInvoiceFinancingLocLoan(LOAN_ID)).thenReturn(false);

        repay(transaction(new BigDecimal("53216.87"), PRINCIPAL, INTEREST, LPI));

        verifyCredit(lpiIncome, LPI);
        verifyNotPosted(overdueReceivable);
    }

    private void repay(LoanTransactionDTO repayment) {
        when(type.isRepayment()).thenReturn(true);
        processor.createJournalEntriesForLoansRepaymentAndWriteOffs(loan(), repayment, office, false, false);
    }

    private void verifyDebit(GLAccount account, BigDecimal amount) {
        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DATE, amount, account);
    }

    private void verifyCredit(GLAccount account, BigDecimal amount) {
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DATE, amount, account);
    }

    private void verifyNotPosted(GLAccount account) {
        verify(helper, never()).createDebitJournalEntryForLoan(any(), anyString(), anyLong(), anyString(), any(), any(), eq(account));
        verify(helper, never()).createCreditJournalEntryForLoan(any(), anyString(), anyLong(), anyString(), any(), any(), eq(account));
    }

    private void verifyDeferredIncomeUntouched() {
        verify(helper, never()).createDebitJournalEntryForLoan(any(), anyString(), eq(DEFERRED_INCOME), anyLong(), any(), anyLong(),
                anyString(), any(), any());
        verify(helper, never()).createCreditJournalEntryForLoan(any(), anyString(), eq(DEFERRED_INCOME), anyLong(), any(), anyLong(),
                anyString(), any(), any());
    }

    private void inject(String fieldName, Object value) throws Exception {
        Field field = CustomAccrualBasedAccountingProcessorForLoan.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(processor, value);
    }

    private LoanTransactionDTO transaction(BigDecimal amount, BigDecimal principal, BigDecimal interest, BigDecimal penalties) {
        LoanTransactionDTO transaction = mock(LoanTransactionDTO.class);
        when(transaction.getTransactionType()).thenReturn(type);
        when(transaction.getTransactionId()).thenReturn(TRANSACTION_ID);
        when(transaction.getTransactionDate()).thenReturn(DATE);
        when(transaction.getPaymentTypeId()).thenReturn(null);
        when(transaction.getAmount()).thenReturn(amount);
        when(transaction.getPrincipal()).thenReturn(principal);
        when(transaction.getInterest()).thenReturn(interest);
        when(transaction.getFees()).thenReturn(null);
        when(transaction.getTaxes()).thenReturn(null);
        when(transaction.getPenalties()).thenReturn(penalties);
        when(transaction.getOverPayment()).thenReturn(null);
        when(transaction.isAccountTransfer()).thenReturn(true);
        return transaction;
    }

    /** Interest is charged but nothing is accrued yet: the case that unwinds deferred income on a Receivable loan. */
    private static CustomLoanDTO loan() {
        CustomLoanDTO loan = new CustomLoanDTO(LOAN_ID, PRODUCT_ID, 1L, CURRENCY, false, false, true, List.of(), false, false, null,
                PRINCIPAL);
        loan.setLocReceivable(true);
        loan.setTotalContractualInterest(INTEREST);
        loan.setTotalInterestCharged(INTEREST);
        loan.setTotalAccruedInterest(BigDecimal.ZERO);
        return loan;
    }
}
