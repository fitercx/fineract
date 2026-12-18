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

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class FallbackSavingsJournalMappingTest {

    private static final String DEPOSIT = JournalEntryOdooTrackingService.FALLBACK_SAVINGS_DEPOSIT_EVENT;
    private static final String WITHDRAWAL = JournalEntryOdooTrackingService.FALLBACK_SAVINGS_WITHDRAWAL_EVENT;

    // No LOCAccountingHelper: FBSA routing must not depend on a loan product lookup
    private final OdooIntegrationReadPlatformServiceImpl service = new OdooIntegrationReadPlatformServiceImpl(null, null);

    @Test
    void fallbackDepositPostsOnBnk9() {
        assertEquals("BNK9", service.findJournalCodeForGlCode("100062", DEPOSIT, true, null));
        assertEquals("BNK9", service.findJournalCodeForGlCode("200080", DEPOSIT, false, null));
    }

    @Test
    void fallbackWithdrawalPostsOnBnk6() {
        assertEquals("BNK6", service.findJournalCodeForGlCode("200080", WITHDRAWAL, true, null));
        assertEquals("BNK6", service.findJournalCodeForGlCode("100062", WITHDRAWAL, false, null));
    }

    @Test
    void oldFallbackControlAccountHasNoJournal() {
        assertNull(service.findJournalCodeForGlCode("22000003", DEPOSIT, false, null));
        assertNull(service.findJournalCodeForGlCode("22000003", WITHDRAWAL, true, null));
    }

    @Test
    void onlyFallbackEventsAreRecognised() {
        assertTrue(JournalEntryOdooTrackingService.isFallbackSavingsEvent(DEPOSIT));
        assertTrue(JournalEntryOdooTrackingService.isFallbackSavingsEvent(WITHDRAWAL));
        assertFalse(JournalEntryOdooTrackingService.isFallbackSavingsEvent("SAVINGS_DEPOSIT"));
        assertFalse(JournalEntryOdooTrackingService.isFallbackSavingsEvent("SAVINGS_WITHDRAWAL"));
        assertFalse(JournalEntryOdooTrackingService.isFallbackSavingsEvent(null));
    }

    @Test
    void fallbackLabelsNameClientEventDateAndAccount() {
        assertEquals("Acme LLC - Fallback Deposit 2026-12-18 - Savings 000007729",
                OdooJournalLineLabelBuilder.buildFallbackSavings("Acme LLC", DEPOSIT, LocalDate.of(2026, 12, 18), "000007729"));
        assertEquals("Fallback Withdrawal 2026-12-18",
                OdooJournalLineLabelBuilder.buildFallbackSavings(null, WITHDRAWAL, LocalDate.of(2026, 12, 18), null));
    }
}
