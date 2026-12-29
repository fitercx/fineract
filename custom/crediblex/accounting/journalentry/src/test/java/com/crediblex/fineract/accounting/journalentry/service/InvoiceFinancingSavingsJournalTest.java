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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.SavingsDTO;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.service.SavingsEnumerations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** Classification, GL pairs and reversals of Invoice Financing savings transactions, through the real helper. */
class InvoiceFinancingSavingsJournalTest {

    private static final long SAVINGS_ID = 7L;
    private static final long PRODUCT_ID = 3L;
    private static final long CASH_MARGIN_TYPE = 11L;
    private static final long INVOICE_DISBURSEMENT_TYPE = 12L;
    private static final long PROCESSING_FEE_TYPE = 13L;
    private static final long BANK_TRANSFER_TYPE = 14L;
    private static final BigDecimal AMOUNT = new BigDecimal("149213.49");
    private static final LocalDate DATE = LocalDate.of(2025, 5, 15);
    private static final String INVOICE_FINANCING = LocProductType.RECEIVABLE_INVOICE_FINANCING.name();
    private static final String RECEIVABLE = LocProductType.RECEIVABLE.name();

    private final Map<String, GLAccount> accounts = new HashMap<>();
    private final Office office = mock(Office.class);
    private JdbcTemplate jdbcTemplate;
    private GLAccountRepository glAccountRepository;
    private AccountingProcessorHelper helper;
    private LOCAccountingHelper locAccountingHelper;
    private InvoiceFinancingSavingsJournalPoster poster;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        glAccountRepository = mock(GLAccountRepository.class);
        helper = mock(AccountingProcessorHelper.class);
        for (String code : List.of("100003", "100062", "200041", "200080", "210002")) {
            GLAccount account = mock(GLAccount.class);
            accounts.put(code, account);
            when(glAccountRepository.findOneByGlCode(code)).thenReturn(Optional.of(account));
        }
        locAccountingHelper = new LOCAccountingHelper(jdbcTemplate, glAccountRepository);
        poster = new InvoiceFinancingSavingsJournalPoster(helper, glAccountRepository, locAccountingHelper);

        stubPaymentType(CASH_MARGIN_TYPE, "Cash Margin Deposit", null);
        stubPaymentType(INVOICE_DISBURSEMENT_TYPE, "Disbursement of Invoice", "DISBURSEMENT_OF_INVOICE");
        stubPaymentType(PROCESSING_FEE_TYPE, "Processing Fee", "PROCESSING_FEE");
        stubPaymentType(BANK_TRANSFER_TYPE, "Bank Transfer", "BANK_TRANSFER");
        stubSavingsProduct("LSA");
        stubAccountLocTypes(INVOICE_FINANCING);
        stubLinkedLoans(1);
    }

    @Test
    void depositGoesToLocClearing() {
        assertPosted(deposit(BANK_TRANSFER_TYPE, false), "100062", "200080");
    }

    @Test
    void refundReversesTheDepositAccounts() {
        assertPosted(withdrawal(BANK_TRANSFER_TYPE, false), "200080", "100062");
    }

    @Test
    void invoicePayoutLeavesTheDisbursementBank() {
        assertPosted(withdrawal(INVOICE_DISBURSEMENT_TYPE, false), "200041", "100003");
    }

    @Test
    void cashMarginOnTheSettlementAccount() {
        assertPosted(deposit(CASH_MARGIN_TYPE, false), "100062", "210002");
    }

    @Test
    void cashMarginReturnOnTheClientCashMarginAccount() {
        stubAccountLocTypes();
        stubCashMarginClientLocTypes(INVOICE_FINANCING);

        assertPosted(withdrawal(BANK_TRANSFER_TYPE, false), "210002", "100062");
    }

    @Test
    void reversalSwapsTheAccounts() {
        assertPosted(deposit(BANK_TRANSFER_TYPE, true), "200080", "100062");
    }

    @Test
    void reversedPayoutReturnsMoneyToTheBank() {
        assertPosted(withdrawal(INVOICE_DISBURSEMENT_TYPE, true), "100003", "200041");
    }

    @Test
    void cashMarginAccountOfMixedClientKeepsProductMapping() {
        stubAccountLocTypes();
        stubCashMarginClientLocTypes(INVOICE_FINANCING, RECEIVABLE);

        assertNotPosted(deposit(CASH_MARGIN_TYPE, false));
    }

    @Test
    void accountSharedWithReceivableIsLeftToTheExistingLogic() {
        stubAccountLocTypes(INVOICE_FINANCING, RECEIVABLE);

        assertNotPosted(deposit(BANK_TRANSFER_TYPE, false));
    }

    @Test
    void activationAccountKeepsActivationFeeAccounting() {
        stubSavingsProduct("LAA");
        stubLinkedLoans(0);

        assertNotPosted(deposit(BANK_TRANSFER_TYPE, false));
        assertNotPosted(withdrawal(PROCESSING_FEE_TYPE, false));
    }

    @Test
    void activationAccountPostsRepaymentsOnceADrawdownIsLinked() {
        stubSavingsProduct("LAA");

        assertPosted(deposit(BANK_TRANSFER_TYPE, false), "100062", "200080");
    }

    @Test
    void accountTransfersAreBookedOnTheLoanSide() {
        SavingsTransactionDTO transfer = transaction(SavingsAccountTransactionType.DEPOSIT, null, false, true);

        assertNotPosted(transfer);
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void missingGlAccountFailsInsteadOfPostingToAnotherAccount() {
        when(glAccountRepository.findOneByGlCode("200080")).thenReturn(Optional.empty());
        SavingsTransactionDTO deposit = deposit(BANK_TRANSFER_TYPE, false);

        assertThrows(GeneralPlatformDomainRuleException.class, () -> poster.post(savings(deposit), deposit, office));
        verifyNoInteractions(helper);
    }

    @Test
    void bothSavingsProcessorsPostTheEntryExactlyOnce() {
        SavingsTransactionDTO deposit = deposit(BANK_TRANSFER_TYPE, false);
        when(helper.getOfficeById(1L)).thenReturn(office);
        new CustomCashBasedAccountingProcessorForSavings(helper, glAccountRepository, jdbcTemplate, locAccountingHelper)
                .createJournalEntriesForSavings(savings(deposit));
        verifyPair("100062", "200080");

        helper = mock(AccountingProcessorHelper.class);
        when(helper.getOfficeById(1L)).thenReturn(office);
        new CustomAccrualBasedAccountingProcessorForSavings(helper, glAccountRepository, jdbcTemplate, locAccountingHelper)
                .createJournalEntriesForSavings(savings(deposit));
        verifyPair("100062", "200080");
    }

    @Test
    void loanTypeIsCheckedAgainstInvoiceFinancingOnly() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(42L), eq(INVOICE_FINANCING))).thenReturn(1);

        assertTrue(locAccountingHelper.isInvoiceFinancingLocLoan(42L));
        assertFalse(locAccountingHelper.isInvoiceFinancingLocLoan(43L));
        assertFalse(locAccountingHelper.isInvoiceFinancingLocLoan(null));
    }

    private void assertPosted(SavingsTransactionDTO transaction, String debitCode, String creditCode) {
        assertTrue(poster.post(savings(transaction), transaction, office));
        verifyPair(debitCode, creditCode);
    }

    private void verifyPair(String debitCode, String creditCode) {
        verify(helper).createDebitJournalEntryForSavings(office, "AED", accounts.get(debitCode), SAVINGS_ID, "501", DATE, AMOUNT);
        verify(helper).createCreditJournalEntryForSavings(office, "AED", accounts.get(creditCode), SAVINGS_ID, "501", DATE, AMOUNT);
    }

    private void assertNotPosted(SavingsTransactionDTO transaction) {
        assertFalse(poster.post(savings(transaction), transaction, office));
        verify(helper, never()).createDebitJournalEntryForSavings(any(), anyString(), any(), anyLong(), anyString(), any(), any());
        verify(helper, never()).createCreditJournalEntryForSavings(any(), anyString(), any(), anyLong(), anyString(), any(), any());
    }

    private void stubAccountLocTypes(String... types) {
        when(jdbcTemplate.queryForList(contains("settlement_savings_account_id"), eq(String.class), eq(SAVINGS_ID), eq(SAVINGS_ID)))
                .thenReturn(List.of(types));
    }

    private void stubCashMarginClientLocTypes(String... types) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), eq(SAVINGS_ID), eq("CMSA"))).thenReturn(List.of(types));
    }

    private void stubLinkedLoans(int count) {
        when(jdbcTemplate.queryForObject(contains("m_portfolio_account_associations"), eq(Integer.class), eq(SAVINGS_ID)))
                .thenReturn(count);
    }

    private void stubSavingsProduct(String shortName) {
        when(jdbcTemplate.queryForObject(contains("m_savings_product"), eq(String.class), eq(PRODUCT_ID))).thenReturn(shortName);
    }

    private void stubPaymentType(long id, String value, String codeName) {
        when(jdbcTemplate.queryForObject(contains("SELECT value"), eq(String.class), eq(id))).thenReturn(value);
        when(jdbcTemplate.queryForObject(contains("SELECT code_name"), eq(String.class), eq(id))).thenReturn(codeName);
    }

    private static SavingsTransactionDTO deposit(Long paymentTypeId, boolean reversed) {
        return transaction(SavingsAccountTransactionType.DEPOSIT, paymentTypeId, reversed, false);
    }

    private static SavingsTransactionDTO withdrawal(Long paymentTypeId, boolean reversed) {
        return transaction(SavingsAccountTransactionType.WITHDRAWAL, paymentTypeId, reversed, false);
    }

    private static SavingsTransactionDTO transaction(SavingsAccountTransactionType type, Long paymentTypeId, boolean reversed,
            boolean accountTransfer) {
        return new SavingsTransactionDTO(1L, paymentTypeId, "501", DATE, SavingsEnumerations.transactionType(type), AMOUNT, reversed,
                List.of(), List.of(), BigDecimal.ZERO, accountTransfer, List.of());
    }

    private static SavingsDTO savings(SavingsTransactionDTO transaction) {
        return new SavingsDTO(SAVINGS_ID, PRODUCT_ID, 1L, "AED", true, false, List.of(transaction));
    }
}
