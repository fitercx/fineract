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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.mockito.stubbing.Answer;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LoanKeyFactStatementReadPlatformServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private LoanKeyFactStatementReadPlatformService service;

    @Test
    void rbfScheduleExcludesWaivedLpiAndKeepsPrincipalPlusInterest() throws Exception {
        stubKfsQueries(loanRow(14677L, "[prod] RBF", null, "20000.00"),
                scheduleRow(2, "3254.74", "265.23", "0", "0", "2.68", "2.68", "0"));

        Map<String, Object> response = service.retrieveKeyFactStatement(14677L);
        Map<String, Object> row = schedule(response).get(0);

        assertThat(loan(response).get("productType")).isEqualTo("RBF");
        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("3519.97");
        assertThat((BigDecimal) row.get("penaltyChargesDue")).isEqualByComparingTo("2.68");
        assertThat(row).doesNotContainKey("penaltyChargesWaived");
        assertThat(sqlUsedForSchedule()).contains("penalty_charges_waived_derived", "penalty_charges_writtenoff_derived",
                "tax_charges_amount");
    }

    @Test
    void rbfUnwaivedLateFeeStaysOnTheRowAndOutOfInstallment() throws Exception {
        stubKfsQueries(loanRow(14677L, "[prod] RBF", null, "20000.00"),
                scheduleRow(3, "3306.13", "213.84", "0", "0", "48.24", "0", "0"));

        Map<String, Object> row = schedule(service.retrieveKeyFactStatement(14677L)).get(0);

        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo("48.24");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("3519.97");
    }

    @Test
    void writtenOffLpiIsRemovedFromLateFee() throws Exception {
        stubKfsQueries(loanRow(14677L, "[prod] RBF", null, "20000.00"),
                scheduleRow(3, "3306.13", "213.84", "0", "0", "45.56", "0", "45.56"));

        Map<String, Object> row = schedule(service.retrieveKeyFactStatement(14677L)).get(0);

        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("3519.97");
    }

    @Test
    void nullPenaltyColumnsMapToZeroLateFee() throws Exception {
        stubKfsQueries(loanRow(14719L, "[prod] Payables Facility", null, "8000.00"),
                scheduleRow(1, "8000.00", "355.07", null, null, null, null, null));

        Map<String, Object> response = service.retrieveKeyFactStatement(14719L);
        Map<String, Object> row = schedule(response).get(0);

        assertThat(loan(response).get("productType")).isEqualTo("PAYABLES_FINANCE");
        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("8355.07");
        assertThat((BigDecimal) row.get("feeChargesDue")).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat((BigDecimal) row.get("taxChargesDue")).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void factorRateInstallmentIncludesFeeAndTax() throws Exception {
        stubKfsQueries(loanRow(14662L, "Factor Rate", "1.10", "148570.00"),
                scheduleRow(1, "1650.78", "0", "15769.80", "9.22", "0", "0", "0"));

        Map<String, Object> response = service.retrieveKeyFactStatement(14662L);
        Map<String, Object> row = schedule(response).get(0);

        assertThat(loan(response).get("productType")).isEqualTo("FACTOR_RATE");
        assertThat((BigDecimal) row.get("feeChargesDue")).isEqualByComparingTo("15769.80");
        assertThat((BigDecimal) row.get("taxChargesDue")).isEqualByComparingTo("9.22");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("17429.80");
        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void receivableLocUsesFactorRateInstallmentWhenFactorRateIsSet() throws Exception {
        stubKfsQueries(loanRow(14667L, "[prod] Receivables Facility", "1.10", "7857.91"),
                scheduleRow(1, "7857.91", "0", "834.08", "43.90", "0", "0", "0"));

        Map<String, Object> response = service.retrieveKeyFactStatement(14667L);
        Map<String, Object> row = schedule(response).get(0);

        assertThat(loan(response).get("productType")).isEqualTo("FACTOR_RATE");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("8735.89");
        assertThat((BigDecimal) row.get("lateFee")).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void invoiceDiscountingInstallmentStaysPrincipalPlusInterest() throws Exception {
        stubKfsQueries(loanRow(14001L, "Invoice Discounting", null, "8000.00"),
                scheduleRow(1, "8000.00", "355.07", "25.00", "1.25", "0", "0", "0"));

        Map<String, Object> response = service.retrieveKeyFactStatement(14001L);
        Map<String, Object> row = schedule(response).get(0);

        assertThat(loan(response).get("productType")).isEqualTo("INVOICE_DISCOUNTING");
        assertThat((BigDecimal) row.get("totalDue")).isEqualByComparingTo("8355.07");
    }

    private String capturedScheduleSql;

    private void stubKfsQueries(final ResultSet loanRs, final ResultSet scheduleRs) throws Exception {
        ResultSet chargesRs = org.mockito.Mockito.mock(ResultSet.class);
        when(chargesRs.getBigDecimal("fee_amount")).thenReturn(BigDecimal.ZERO);
        when(chargesRs.getBigDecimal("penalty_amount")).thenReturn(BigDecimal.ZERO);
        when(chargesRs.getBigDecimal("tax_amount")).thenReturn(BigDecimal.ZERO);

        when(jdbcTemplate.queryForObject(anyString(), any(RowMapper.class), any())).thenAnswer((Answer<Object>) invocation -> {
            String sql = invocation.getArgument(0);
            RowMapper<?> mapper = invocation.getArgument(1);
            if (sql.contains("FROM m_loan l")) {
                return mapper.mapRow(loanRs, 0);
            }
            if (sql.contains("m_kfs_template")) {
                throw new EmptyResultDataAccessException(1);
            }
            if (sql.contains("m_loan_charge")) {
                return mapper.mapRow(chargesRs, 0);
            }
            throw new AssertionError("Unexpected queryForObject SQL: " + sql);
        });

        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any())).thenAnswer((Answer<List<Map<String, Object>>>) invocation -> {
            capturedScheduleSql = invocation.getArgument(0);
            RowMapper<Map<String, Object>> mapper = invocation.getArgument(1);
            return List.of(mapper.mapRow(scheduleRs, 0));
        });
    }

    private String sqlUsedForSchedule() {
        return capturedScheduleSql;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loan(final Map<String, Object> response) {
        return (Map<String, Object>) response.get("loan");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> schedule(final Map<String, Object> response) {
        return (List<Map<String, Object>>) response.get("repaymentSchedule");
    }

    private ResultSet loanRow(final Long id, final String productName, final String factorRate, final String principal) throws Exception {
        ResultSet rs = org.mockito.Mockito.mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(id);
        when(rs.getString("account_no")).thenReturn("0000" + id);
        when(rs.getString("external_id")).thenReturn("EXT-" + id);
        when(rs.getString("borrower_name")).thenReturn("Test Borrower");
        when(rs.getString("product_name")).thenReturn(productName);
        when(rs.getString("currency_code")).thenReturn("AED");
        when(rs.getBigDecimal("approved_principal")).thenReturn(new BigDecimal(principal));
        when(rs.getBigDecimal("principal_amount")).thenReturn(new BigDecimal(principal));
        when(rs.getBigDecimal("net_disbursal_amount")).thenReturn(new BigDecimal(principal));
        when(rs.getDate("approvedon_date")).thenReturn(Date.valueOf("2026-10-01"));
        when(rs.getDate("disbursement_date")).thenReturn(Date.valueOf("2026-10-03"));
        when(rs.getDate("expected_maturedon_date")).thenReturn(Date.valueOf("2027-04-05"));
        when(rs.getObject("number_of_repayments", Integer.class)).thenReturn(6);
        when(rs.getObject("repay_every", Integer.class)).thenReturn(1);
        when(rs.getObject("repayment_period_frequency_enum", Integer.class)).thenReturn(2);
        when(rs.getObject("loan_status_id", Integer.class)).thenReturn(300);
        when(rs.getBigDecimal("annual_nominal_interest_rate")).thenReturn(new BigDecimal("12.00"));
        when(rs.getBigDecimal("nominal_interest_rate_per_period")).thenReturn(new BigDecimal("1.00"));
        when(rs.getBigDecimal("factor_rate")).thenReturn(factorRate == null ? null : new BigDecimal(factorRate));
        return rs;
    }

    private ResultSet scheduleRow(final int installment, final String principal, final String interest, final String fee, final String tax,
            final String penalty, final String waived, final String writtenOff) throws Exception {
        ResultSet rs = org.mockito.Mockito.mock(ResultSet.class);
        when(rs.getInt("installment")).thenReturn(installment);
        when(rs.getDate("duedate")).thenReturn(Date.valueOf("2026-12-03"));
        when(rs.getBigDecimal("principal_amount")).thenReturn(decimal(principal));
        when(rs.getBigDecimal("interest_amount")).thenReturn(decimal(interest));
        when(rs.getBigDecimal("fee_charges_amount")).thenReturn(decimal(fee));
        when(rs.getBigDecimal("tax_charges_amount")).thenReturn(decimal(tax));
        when(rs.getBigDecimal("penalty_charges_amount")).thenReturn(decimal(penalty));
        when(rs.getBigDecimal("penalty_charges_waived_derived")).thenReturn(decimal(waived));
        when(rs.getBigDecimal("penalty_charges_writtenoff_derived")).thenReturn(decimal(writtenOff));
        when(rs.getBigDecimal("principal_completed_derived")).thenReturn(BigDecimal.ZERO);
        when(rs.getBigDecimal("interest_completed_derived")).thenReturn(BigDecimal.ZERO);
        when(rs.getBigDecimal("fee_charges_completed_derived")).thenReturn(BigDecimal.ZERO);
        when(rs.getBigDecimal("penalty_charges_completed_derived")).thenReturn(BigDecimal.ZERO);
        when(rs.getBoolean("completed_derived")).thenReturn(false);
        return rs;
    }

    private BigDecimal decimal(final String value) {
        return value == null ? null : new BigDecimal(value);
    }
}
