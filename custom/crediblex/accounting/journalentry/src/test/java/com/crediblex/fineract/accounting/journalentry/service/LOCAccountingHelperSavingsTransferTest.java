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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loanaccount.util.SavingsToSavingsTransferContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.service.SavingsEnumerations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class LOCAccountingHelperSavingsTransferTest {

    private JdbcTemplate jdbcTemplate;
    private LOCAccountingHelper locAccountingHelper;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        locAccountingHelper = new LOCAccountingHelper(jdbcTemplate, mock(GLAccountRepository.class));
    }

    @Test
    void transferLegsInsideSavingsToSavingsTransferAreSkipped() {
        assertTrue(SavingsToSavingsTransferContext.run(() -> locAccountingHelper
                .isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.DEPOSIT, true, false))));
        assertTrue(SavingsToSavingsTransferContext.run(() -> locAccountingHelper
                .isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.WITHDRAWAL, true, false))));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void transferLegOutsideSavingsToSavingsTransferIsNotSkipped() {
        assertFalse(
                locAccountingHelper.isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.WITHDRAWAL, true, false)));
        assertFalse(SavingsToSavingsTransferContext.isActive());
    }

    @Test
    void directDepositInsideContextIsNotSkipped() {
        assertFalse(SavingsToSavingsTransferContext.run(() -> locAccountingHelper
                .isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.DEPOSIT, false, false))));
    }

    @Test
    void contextIsClearedAfterRun() {
        SavingsToSavingsTransferContext.run(() -> null);

        assertFalse(SavingsToSavingsTransferContext.isActive());
    }

    @Test
    void reversedSavingsToSavingsLegWithoutJournalsIsSkipped() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(25430L), eq(25430L), eq(25430L))).thenReturn(1);

        assertTrue(locAccountingHelper.isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.DEPOSIT, true, true)));
    }

    @Test
    void reversedLegThatWasJournalledOrIsNotSavingsToSavingsStillReverses() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(25430L), eq(25430L), eq(25430L))).thenReturn(0);

        assertFalse(locAccountingHelper.isSavingsToSavingsTransferWithoutJournals(txn(SavingsAccountTransactionType.WITHDRAWAL, true, true)));
    }

    @Test
    void fallbackSavingsProductIsDetectedByShortName() {
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(2L))).thenReturn("FBSA");
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class), eq(67L))).thenReturn("RDA");

        assertTrue(locAccountingHelper.isFallbackSavingsProduct(2L));
        assertFalse(locAccountingHelper.isFallbackSavingsProduct(67L));
        assertFalse(locAccountingHelper.isFallbackSavingsProduct(null));
    }

    private static SavingsTransactionDTO txn(SavingsAccountTransactionType type, boolean accountTransfer, boolean reversed) {
        return new SavingsTransactionDTO(1L, null, "25430", LocalDate.of(2026, 12, 18), SavingsEnumerations.transactionType(type),
                new BigDecimal("100.00"), reversed, List.of(), List.of(), BigDecimal.ZERO, accountTransfer, List.of());
    }
}
