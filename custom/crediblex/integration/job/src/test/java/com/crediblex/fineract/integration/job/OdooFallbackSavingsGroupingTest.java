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
package com.crediblex.fineract.integration.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSync;
import com.crediblex.fineract.integration.odoo.service.JournalEntryOdooTrackingService;
import java.util.List;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.junit.jupiter.api.Test;

class OdooFallbackSavingsGroupingTest {

    @Test
    void fallbackEntriesAreGroupedPerSavingsTransaction() {
        JournalEntryOdooSync depositDebit = sync(1L, 501L, JournalEntryOdooTrackingService.FALLBACK_SAVINGS_DEPOSIT_EVENT);
        JournalEntryOdooSync depositCredit = sync(2L, 501L, JournalEntryOdooTrackingService.FALLBACK_SAVINGS_DEPOSIT_EVENT);
        JournalEntryOdooSync withdrawalDebit = sync(3L, 502L, JournalEntryOdooTrackingService.FALLBACK_SAVINGS_WITHDRAWAL_EVENT);
        JournalEntryOdooSync withdrawalCredit = sync(4L, 502L, JournalEntryOdooTrackingService.FALLBACK_SAVINGS_WITHDRAWAL_EVENT);

        List<List<JournalEntryOdooSync>> groups = OdooJournalEntriesSyncJobTasklet
                .groupSavingsEntriesByTransaction(List.of(depositDebit, withdrawalDebit, depositCredit, withdrawalCredit));

        assertEquals(List.of(List.of(depositDebit, depositCredit), List.of(withdrawalDebit, withdrawalCredit)), groups);
    }

    @Test
    void invoiceFinancingCashMarginIsGroupedPerSavingsTransaction() {
        JournalEntryOdooSync depositDebit = sync(1L, 601L, JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_DEPOSIT_EVENT);
        JournalEntryOdooSync depositCredit = sync(2L, 601L, JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_DEPOSIT_EVENT);
        JournalEntryOdooSync returnDebit = sync(3L, 602L, JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_RETURN_EVENT);
        JournalEntryOdooSync returnCredit = sync(4L, 602L, JournalEntryOdooTrackingService.INVOICE_FINANCING_CASH_MARGIN_RETURN_EVENT);

        List<List<JournalEntryOdooSync>> groups = OdooJournalEntriesSyncJobTasklet
                .groupSavingsEntriesByTransaction(List.of(depositDebit, depositCredit, returnDebit, returnCredit));

        assertEquals(List.of(List.of(depositDebit, depositCredit), List.of(returnDebit, returnCredit)), groups);
    }

    @Test
    void rowsTaggedBeforeFallbackEventsAreNotPickedUp() {
        List<List<JournalEntryOdooSync>> groups = OdooJournalEntriesSyncJobTasklet.groupSavingsEntriesByTransaction(List.of(
                sync(5L, 503L, "SAVINGS_DEPOSIT"), sync(6L, 504L, "SAVINGS_WITHDRAWAL"), sync(7L, 505L, "SAVINGS_DEPOSIT_TO_CASH_MARGIN")));

        assertTrue(groups.isEmpty());
    }

    private static JournalEntryOdooSync sync(Long journalEntryId, Long savingsTransactionId, String businessEventType) {
        JournalEntry journalEntry = mock(JournalEntry.class);
        when(journalEntry.getSavingsTransactionId()).thenReturn(savingsTransactionId);
        return new JournalEntryOdooSync(journalEntry, null, businessEventType);
    }
}
