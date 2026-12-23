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

import static org.mockito.ArgumentMatchers.any;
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
import org.apache.fineract.accounting.common.AccountingConstants;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.organisation.office.domain.Office;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CustomAccrualBasedAccountingProcessorForLoanFactoringTest {

    private static final Long LOAN_ID = 22612L;
    private static final Long PRODUCT_ID = 600L;
    private static final Long OFFICE_ID = 1L;
    private static final String CURRENCY = "AED";
    private static final String TRANSACTION_ID = "975060";
    private static final LocalDate DISBURSE_DATE = LocalDate.of(2026, 12, 1);
    private static final BigDecimal PRINCIPAL = new BigDecimal("40000.00");

    private AccountingProcessorHelper helper;
    private LOCAccountingHelper locAccountingHelper;
    private CustomAccrualBasedAccountingProcessorForLoan processor;
    private Office office;
    private GLAccount factoringReceivable;
    private GLAccount factoringPayable;
    private GLAccount invoiceDiscountingPayable;

    @BeforeEach
    void setUp() throws Exception {
        helper = mock(AccountingProcessorHelper.class);
        locAccountingHelper = mock(LOCAccountingHelper.class);
        processor = new CustomAccrualBasedAccountingProcessorForLoan(helper, mock(JournalEntryWritePlatformService.class));
        inject("locAccountingHelper", locAccountingHelper);

        office = mock(Office.class);
        factoringReceivable = mock(GLAccount.class);
        factoringPayable = mock(GLAccount.class);
        invoiceDiscountingPayable = mock(GLAccount.class);
        when(locAccountingHelper.getFactoringLoanReceivableGLAccount()).thenReturn(factoringReceivable);
        when(locAccountingHelper.getFactoringPayableGLAccount()).thenReturn(factoringPayable);
        when(locAccountingHelper.getReceivableLOCGLAccount()).thenReturn(invoiceDiscountingPayable);
        when(locAccountingHelper.isLOCReceivableLoanProduct(PRODUCT_ID)).thenReturn(true);
    }

    @Test
    void factoringDisbursementUsesLocTypeGlsEvenWhenProductIsInvoiceDiscounting() {
        when(locAccountingHelper.isFactoringLocLoan(LOAN_ID)).thenReturn(true);

        processor.createJournalEntriesForDisbursements(factoringLoan(), disbursement(), office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL,
                factoringReceivable);
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL,
                factoringPayable);
        verify(helper, never()).createDebitJournalEntryForLoan(eq(office), eq(CURRENCY),
                eq(AccountingConstants.AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue()), eq(PRODUCT_ID), any(), eq(LOAN_ID),
                eq(TRANSACTION_ID), eq(DISBURSE_DATE), eq(PRINCIPAL));
        verify(helper, never()).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL,
                invoiceDiscountingPayable);
    }

    @Test
    void invoiceDiscountingDisbursementKeepsProductPortfolioAndPayable() {
        when(locAccountingHelper.isFactoringLocLoan(LOAN_ID)).thenReturn(false);

        processor.createJournalEntriesForDisbursements(factoringLoan(), disbursement(), office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY,
                AccountingConstants.AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue(), PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DISBURSE_DATE, PRINCIPAL);
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL,
                invoiceDiscountingPayable);
        verify(helper, never()).createDebitJournalEntryForLoan(eq(office), eq(CURRENCY), eq(LOAN_ID), eq(TRANSACTION_ID), eq(DISBURSE_DATE),
                eq(PRINCIPAL), any(GLAccount.class));
        verify(locAccountingHelper, never()).getFactoringPayableGLAccount();
    }

    @Test
    void factoringDisbursementDoesNotPostReceivableUpfrontInterest() {
        when(locAccountingHelper.isFactoringLocLoan(LOAN_ID)).thenReturn(true);
        CustomLoanDTO loan = factoringLoan();
        loan.setLocReceivable(true);
        loan.setTotalContractualInterest(new BigDecimal("313.36"));

        processor.createJournalEntriesForDisbursements(loan, disbursement(), office);

        verify(helper, never()).createDebitJournalEntryForLoan(office, CURRENCY,
                AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(), PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DISBURSE_DATE, new BigDecimal("313.36"));
        verify(helper, never()).createCreditJournalEntryForLoan(office, CURRENCY,
                AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DISBURSE_DATE, new BigDecimal("313.36"));
    }

    @Test
    void receivableDisbursementStillPostsUpfrontInterest() {
        when(locAccountingHelper.isFactoringLocLoan(LOAN_ID)).thenReturn(false);
        CustomLoanDTO loan = factoringLoan();
        loan.setLocReceivable(true);
        loan.setTotalContractualInterest(new BigDecimal("313.36"));

        processor.createJournalEntriesForDisbursements(loan, disbursement(), office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY,
                AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(), PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DISBURSE_DATE, new BigDecimal("313.36"));
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY,
                AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), PRODUCT_ID, null, LOAN_ID, TRANSACTION_ID,
                DISBURSE_DATE, new BigDecimal("313.36"));
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL,
                invoiceDiscountingPayable);
    }

    @Test
    void payableDisbursementStillCreditsPayableLocAccount() {
        when(locAccountingHelper.isFactoringLocLoan(LOAN_ID)).thenReturn(false);
        when(locAccountingHelper.isLOCReceivableLoanProduct(PRODUCT_ID)).thenReturn(false);
        when(locAccountingHelper.isPayableLOCProduct(PRODUCT_ID)).thenReturn(true);
        GLAccount payableLoc = mock(GLAccount.class);
        when(locAccountingHelper.getPayableLOCGLAccount()).thenReturn(payableLoc);
        CustomLoanDTO loan = factoringLoan();
        loan.setLocReceivable(false);

        processor.createJournalEntriesForDisbursements(loan, disbursement(), office);

        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, DISBURSE_DATE, PRINCIPAL, payableLoc);
        verify(locAccountingHelper, never()).getFactoringPayableGLAccount();
        verify(locAccountingHelper, never()).getFactoringLoanReceivableGLAccount();
    }

    private void inject(String fieldName, Object value) throws Exception {
        Field field = CustomAccrualBasedAccountingProcessorForLoan.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(processor, value);
    }

    private static LoanTransactionDTO disbursement() {
        LoanTransactionDTO transaction = mock(LoanTransactionDTO.class);
        when(transaction.getTransactionId()).thenReturn(TRANSACTION_ID);
        when(transaction.getTransactionDate()).thenReturn(DISBURSE_DATE);
        when(transaction.getAmount()).thenReturn(PRINCIPAL);
        when(transaction.getOverPayment()).thenReturn(BigDecimal.ZERO);
        when(transaction.getPaymentTypeId()).thenReturn(null);
        when(transaction.isLoanToLoanTransfer()).thenReturn(false);
        when(transaction.isAccountTransfer()).thenReturn(true);
        return transaction;
    }

    private static CustomLoanDTO factoringLoan() {
        CustomLoanDTO loan = new CustomLoanDTO(LOAN_ID, PRODUCT_ID, OFFICE_ID, CURRENCY, false, false, true, List.of(), false, false, null,
                PRINCIPAL);
        loan.setLocReceivable(false);
        loan.setFactorRateEnabled(false);
        return loan;
    }
}
