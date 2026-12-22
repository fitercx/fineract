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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.accounting.journalentry.service.LOCAccountingHelper;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSyncRepository;
import com.crediblex.fineract.portfolio.accountdetails.service.CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl;
import java.util.List;
import java.util.Optional;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsProduct;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class FallbackSavingsTrackingEventTest {

    private static final long TXN_ID = 26950L;

    private JdbcTemplate jdbcTemplate;
    private SavingsAccountTransactionRepository savingsAccountTransactionRepository;
    private LOCAccountingHelper locAccountingHelper;
    private JournalEntryOdooTrackingService trackingService;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        savingsAccountTransactionRepository = mock(SavingsAccountTransactionRepository.class);
        locAccountingHelper = mock(LOCAccountingHelper.class);
        CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl accountDetailsService = mock(
                CredXAccountDetailsReadPlatformServiceJpaRepositoryImpl.class);
        when(accountDetailsService.getJdbcTemplate()).thenReturn(jdbcTemplate);

        trackingService = new JournalEntryOdooTrackingService(mock(BusinessEventNotifierService.class),
                mock(JournalEntryOdooSyncRepository.class), mock(LoanTransactionRepository.class), savingsAccountTransactionRepository,
                accountDetailsService, locAccountingHelper);

        SavingsProduct product = mock(SavingsProduct.class);
        when(product.getId()).thenReturn(2L);
        SavingsAccount account = mock(SavingsAccount.class);
        when(account.getProduct()).thenReturn(product);
        SavingsAccountTransaction transaction = mock(SavingsAccountTransaction.class);
        when(transaction.getSavingsAccount()).thenReturn(account);
        when(savingsAccountTransactionRepository.findById(TXN_ID)).thenReturn(Optional.of(transaction));
    }

    @Test
    void fallbackDepositAndWithdrawalGetFallbackEvents() {
        when(locAccountingHelper.isFallbackSavingsProduct(2L)).thenReturn(true);

        stubTransactionType(1);
        assertEquals(JournalEntryOdooTrackingService.FALLBACK_SAVINGS_DEPOSIT_EVENT,
                trackingService.getBusinessEventTypeFromSavingsTransaction(TXN_ID, "200080", false));

        stubTransactionType(2);
        assertEquals(JournalEntryOdooTrackingService.FALLBACK_SAVINGS_WITHDRAWAL_EVENT,
                trackingService.getBusinessEventTypeFromSavingsTransaction(TXN_ID, "200080", true));
    }

    @Test
    void otherSavingsProductsKeepExistingEvents() {
        when(locAccountingHelper.isFallbackSavingsProduct(2L)).thenReturn(false);

        stubTransactionType(1);
        assertEquals("SAVINGS_DEPOSIT", trackingService.getBusinessEventTypeFromSavingsTransaction(TXN_ID, "200080", false));

        stubTransactionType(2);
        assertEquals("SAVINGS_WITHDRAWAL", trackingService.getBusinessEventTypeFromSavingsTransaction(TXN_ID, "200080", true));
    }

    private void stubTransactionType(int transactionTypeEnum) {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(TXN_ID))).thenReturn(List.of(transactionTypeEnum));
    }
}
