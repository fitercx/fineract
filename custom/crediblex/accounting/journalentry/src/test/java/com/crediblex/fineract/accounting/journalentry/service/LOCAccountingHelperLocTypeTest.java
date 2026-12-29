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
import static org.mockito.AdditionalMatchers.and;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import java.util.List;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

class LOCAccountingHelperLocTypeTest {

    private static final String RECEIVABLE = LocProductType.RECEIVABLE.name();
    private static final String NON_RECOURSE = LocProductType.RECEIVABLE_NON_RECOURSE.name();
    private static final String INVOICE_FINANCING = LocProductType.RECEIVABLE_INVOICE_FINANCING.name();

    private JdbcTemplate jdbcTemplate;
    private LOCAccountingHelper locAccountingHelper;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        locAccountingHelper = new LOCAccountingHelper(jdbcTemplate, mock(GLAccountRepository.class));
    }

    @Test
    void loanOnOdooExcludedLocIsDetected() {
        stubOdooExcludedCount(1);

        assertTrue(locAccountingHelper.isOdooExcludedLocLoan(42L));
    }

    @Test
    void loanOnOtherLocIsNotOdooExcluded() {
        stubOdooExcludedCount(0);

        assertFalse(locAccountingHelper.isOdooExcludedLocLoan(42L));
    }

    @Test
    void loanOnFullDisbursalLocIsDetected() {
        stubLoanTypeCount(1);

        assertTrue(locAccountingHelper.isFullDisbursalLocLoan(42L));
    }

    @Test
    void loanOnShortDisbursedLocIsNotFullDisbursal() {
        stubLoanTypeCount(0);

        assertFalse(locAccountingHelper.isFullDisbursalLocLoan(42L));
    }

    @Test
    void loanQueryFiltersOnEveryTypeOfTheGroup() {
        stubLoanTypeCount(1);

        locAccountingHelper.isFullDisbursalLocLoan(42L);

        verify(jdbcTemplate).queryForObject(contains("loc.product_type IN (?, ?)"), eq(Integer.class), eq(42L), eq(NON_RECOURSE),
                eq(INVOICE_FINANCING));
    }

    @Test
    void nullLoanIsNotOfAnyGroup() {
        assertFalse(locAccountingHelper.isOdooExcludedLocLoan(null));
        assertFalse(locAccountingHelper.isFullDisbursalLocLoan(null));
    }

    @Test
    void loanLookupFailurePropagates() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(42L), eq(NON_RECOURSE), eq(INVOICE_FINANCING)))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(42L), eq(NON_RECOURSE)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThrows(DataAccessResourceFailureException.class, () -> locAccountingHelper.isOdooExcludedLocLoan(42L));
        assertThrows(DataAccessResourceFailureException.class, () -> locAccountingHelper.isFullDisbursalLocLoan(42L));
    }

    @Test
    void accountServingOnlyNonRecourseIsExcluded() {
        stubSavingsAccountTypes(List.of(NON_RECOURSE));

        assertTrue(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void accountServingOnlyInvoiceFinancingIsNotExcluded() {
        stubSavingsAccountTypes(List.of(INVOICE_FINANCING));

        assertFalse(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void accountSharedByNonRecourseAndInvoiceFinancingIsNotExcluded() {
        stubSavingsAccountTypes(List.of(NON_RECOURSE, INVOICE_FINANCING));

        assertFalse(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void accountSharedWithReceivableIsNotExcluded() {
        stubSavingsAccountTypes(List.of(INVOICE_FINANCING, RECEIVABLE));

        assertFalse(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void accountSharedWithLoanWithoutLocIsNotExcluded() {
        stubSavingsAccountTypes(List.of(NON_RECOURSE, "NONE"));

        assertFalse(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void savingsQueryChecksSettlementAndAssociatedLoans() {
        stubSavingsAccountTypes(List.of(NON_RECOURSE));

        locAccountingHelper.isOdooExcludedLocSavingsAccount(7L);

        verify(jdbcTemplate).queryForList(
                and(contains("settlement_savings_account_id"), and(contains("m_portfolio_account_associations"), contains("LEFT JOIN"))),
                eq(String.class), eq(7L), eq(7L));
    }

    @Test
    void unlinkedSavingsAccountIsNotExcluded() {
        stubSavingsAccountTypes(List.of());

        assertFalse(locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    @Test
    void savingsLookupFailurePropagates() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), eq(7L), eq(7L)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThrows(DataAccessResourceFailureException.class, () -> locAccountingHelper.isOdooExcludedLocSavingsAccount(7L));
    }

    private void stubOdooExcludedCount(int count) {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(42L), eq(NON_RECOURSE))).thenReturn(count);
    }

    private void stubLoanTypeCount(int count) {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(42L), eq(NON_RECOURSE), eq(INVOICE_FINANCING)))
                .thenReturn(count);
    }

    private void stubSavingsAccountTypes(List<String> types) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), eq(7L), eq(7L))).thenReturn(types);
    }
}
