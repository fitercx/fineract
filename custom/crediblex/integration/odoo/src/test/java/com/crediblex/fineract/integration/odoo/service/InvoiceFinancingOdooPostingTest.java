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
package com.crediblex.fineract.integration.odoo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.accounting.journalentry.service.InvoiceFinancingSavingsEvent;
import com.crediblex.fineract.accounting.journalentry.service.LOCAccountingHelper;
import com.crediblex.fineract.integration.odoo.client.OdooApiClient;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSync;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSyncRepository;
import com.crediblex.fineract.portfolio.accountdetails.service.CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsProduct;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class InvoiceFinancingOdooPostingTest {

    private static final String MARGIN_DEPOSIT = JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_DEPOSIT_EVENT;
    private static final String MARGIN_RETURN = JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_RETURN_EVENT;
    private static final BigDecimal LPI = new BigDecimal("207.12");

    private final OdooIntegrationReadPlatformServiceImpl mapping = new OdooIntegrationReadPlatformServiceImpl(null, null);

    @Test
    void bothCashMarginLegsShareTheCashMarginJournal() {
        for (String event : List.of(MARGIN_DEPOSIT, MARGIN_RETURN)) {
            assertEquals("BNK7", mapping.findJournalCodeForGlCode("100062", event, true, null));
            assertEquals("BNK7", mapping.findJournalCodeForGlCode("210002", event, false, null));
            assertNull(mapping.findJournalCodeForGlCode("200080", event, false, null));
        }
    }

    @Test
    void overdueReceivableIsPostedWithTheClosure() {
        assertEquals("BNK2", mapping.findReceivableLOCJournalCodeForGlCode("100030", "REPAYMENT", true));
        assertEquals("BNK8", mapping.findReceivableLOCJournalCodeForGlCode("100030", "EARLY_CLOSURE", false));
    }

    @Test
    void cashMarginMovesAreLabelled() {
        LocalDate date = LocalDate.of(2025, 5, 15);
        assertTrue(OdooJournalLineLabelBuilder.buildSavings("Acme LLC", MARGIN_DEPOSIT, date, "000012").contains("Cash Margin Deposit"));
        assertTrue(OdooJournalLineLabelBuilder.buildSavings("Acme LLC", MARGIN_RETURN, date, "000012").contains("Cash Margin Return"));
    }

    @Test
    void lateClosureMoveKeepsBoth100030LinesWithoutRbfIncome() {
        List<Map<String, Object>> lines = postRepayment(List.of(entry(1L, "200080", "53216.87", true),
                entry(2L, "100032", "50400.00", false), entry(3L, "100035", "2609.75", false), entry(4L, "300014", "207.12", false),
                entry(5L, "100030", "207.12", true), entry(6L, "100030", "207.12", false)));

        assertEquals(6, lines.size());
        List<Map<String, Object>> overdue = lines.stream().filter(line -> line.get("account_id").equals(100030)).toList();
        assertEquals(2, overdue.size());
        assertEquals(LPI, sum(overdue, "debit"));
        assertEquals(LPI, sum(overdue, "credit"));
        assertTrue(lines.stream().noneMatch(line -> line.get("account_id").equals(300015)));
        assertEquals(sum(lines, "debit"), sum(lines, "credit"));
    }

    @Test
    void oneSided100030StillAddsTheRbfLines() {
        List<Map<String, Object>> lines = postRepayment(List.of(entry(1L, "210003", "207.12", true), entry(2L, "100030", "207.12", false)));

        assertTrue(lines.stream().anyMatch(line -> line.get("account_id").equals(300015)));
        assertFalse(OdooJournalEntryService.isOverdueReceivableSettledInSameMove(List.of(entry(2L, "100030", "207.12", false))));
    }

    @Test
    void cashMarginIsTrackedWithoutTheLinkedLoan() {
        JournalEntryOdooSync tracked = track(InvoiceFinancingSavingsEvent.CASH_MARGIN_RETURNED, 2);

        assertEquals(MARGIN_RETURN, tracked.getBusinessEventType());
        assertNull(tracked.getLoanId());
    }

    @Test
    void repaymentDepositIsTrackedAgainstTheLinkedLoan() {
        JournalEntryOdooSync tracked = track(InvoiceFinancingSavingsEvent.DEPOSIT, 1);

        assertEquals("SAVINGS_DEPOSIT", tracked.getBusinessEventType());
        assertEquals(42L, tracked.getLoanId());
    }

    @Test
    void payoutIsTrackedAsWithdrawal() {
        assertEquals("SAVINGS_WITHDRAWAL", track(InvoiceFinancingSavingsEvent.PAYOUT, 2).getBusinessEventType());
    }

    private static JournalEntryOdooSync track(InvoiceFinancingSavingsEvent event, int transactionType) {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl accountDetails = mock(
                CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl.class);
        when(accountDetails.getJdbcTemplate()).thenReturn(jdbcTemplate);
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(501L))).thenReturn(List.of(transactionType));
        when(jdbcTemplate.queryForList(anyString(), eq(Long.class), eq(501L))).thenReturn(List.of(11L));
        when(jdbcTemplate.queryForList(anyString(), eq(Long.class), eq(7L))).thenReturn(List.of(42L));
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), eq(501L))).thenReturn(7L);

        SavingsProduct product = mock(SavingsProduct.class);
        when(product.getId()).thenReturn(3L);
        SavingsAccount account = mock(SavingsAccount.class);
        when(account.getId()).thenReturn(7L);
        when(account.getProduct()).thenReturn(product);
        SavingsAccountTransaction transaction = mock(SavingsAccountTransaction.class);
        when(transaction.getSavingsAccount()).thenReturn(account);
        SavingsAccountTransactionRepository transactions = mock(SavingsAccountTransactionRepository.class);
        when(transactions.findById(501L)).thenReturn(Optional.of(transaction));
        LOCAccountingHelper locAccountingHelper = mock(LOCAccountingHelper.class);
        when(locAccountingHelper.resolveInvoiceFinancingSavingsEvent(7L, 3L, 11L, transactionType == 1)).thenReturn(Optional.of(event));

        JournalEntryOdooSyncRepository repository = mock(JournalEntryOdooSyncRepository.class);
        JournalEntry journalEntry = entry(1L, "100062", "100000.00", true);
        when(journalEntry.getSavingsTransactionId()).thenReturn(501L);
        when(journalEntry.getLoanTransactionId()).thenReturn(null);
        new JournalEntryOdooTrackingService(mock(BusinessEventNotifierService.class), repository, mock(LoanTransactionRepository.class),
                transactions, accountDetails, locAccountingHelper).createTrackingRecord(journalEntry);

        ArgumentCaptor<JournalEntryOdooSync> saved = ArgumentCaptor.forClass(JournalEntryOdooSync.class);
        verify(repository).save(saved.capture());
        return saved.getValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> postRepayment(List<JournalEntry> entries) {
        OdooApiClient client = mock(OdooApiClient.class);
        OdooIntegrationReadPlatformService integration = mock(OdooIntegrationReadPlatformService.class);
        when(client.authenticate()).thenReturn(1);
        when(client.create(any(), anyString(), any())).thenReturn(900L);
        when(client.postAccountMove(any(), any())).thenReturn(true);
        when(client.searchRead(any(), anyString(), any(), any())).thenReturn(List.of(Map.of("id", 1)));
        when(integration.getJournalIdForGlCode(anyString(), anyString(), anyBoolean(), any())).thenReturn(2);
        when(integration.getOdooAccountId(anyString())).thenAnswer(call -> Integer.valueOf(call.getArgument(0, String.class)));

        List<JournalEntryOdooSync> syncs = entries.stream().map(entry -> new JournalEntryOdooSync(entry, 42L, "REPAYMENT")).toList();
        new OdooJournalEntryService(client, integration, mock(JdbcTemplate.class)).postJournalEntriesForLoanWithTracking(42L, syncs);

        ArgumentCaptor<Map<String, Object>> move = ArgumentCaptor.forClass(Map.class);
        verify(client).create(any(), eq("account.move"), move.capture());
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Object line : (List<Object>) move.getValue().get("line_ids")) {
            lines.add((Map<String, Object>) ((List<Object>) line).get(2));
        }
        return lines;
    }

    private static BigDecimal sum(List<Map<String, Object>> lines, String side) {
        return lines.stream().map(line -> (BigDecimal) line.get(side)).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static JournalEntry entry(Long id, String glCode, String amount, boolean debit) {
        GLAccount account = mock(GLAccount.class);
        when(account.getGlCode()).thenReturn(glCode);
        JournalEntry entry = mock(JournalEntry.class);
        when(entry.getId()).thenReturn(id);
        when(entry.getGlAccount()).thenReturn(account);
        when(entry.getAmount()).thenReturn(new BigDecimal(amount));
        when(entry.isDebitEntry()).thenReturn(debit);
        when(entry.getTransactionDate()).thenReturn(LocalDate.of(2025, 5, 15));
        return entry;
    }
}
