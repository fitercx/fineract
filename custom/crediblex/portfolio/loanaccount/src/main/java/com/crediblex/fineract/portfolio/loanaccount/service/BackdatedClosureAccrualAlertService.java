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

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Outbox for accruals that a backdated closure reversed after the month-end job had already summed them for Odoo.
 * Finance corrects Odoo by hand; the Odoo sync job sends the pending rows to Slack.
 */
@Service
@RequiredArgsConstructor
public class BackdatedClosureAccrualAlertService {

    private static final String RECORD_SQL = """
            INSERT INTO m_loan_accrual_reversal_alert (loan_id, accrual_transaction_id, accrual_date, amount, audit_id, closure_date,
                                                       created_on_utc)
            SELECT t.loan_id, t.id, t.transaction_date, t.amount,
                   (SELECT MAX(a.id) FROM m_loan_monthly_accrual_job_run_audit a
                    WHERE a.loan_id = t.loan_id AND t.id::text = ANY (string_to_array(a.accrual_transaction_ids, ','))),
                   ?, NOW()
            FROM m_loan_transaction t
            WHERE t.loan_id = ? AND t.id = ANY (?) AND t.is_processed_by_monthly_job = TRUE
            ON CONFLICT (accrual_transaction_id) DO NOTHING
            """;

    private static final String PENDING_SQL = """
            SELECT r.id, l.account_no, r.closure_date, r.accrual_transaction_id, r.accrual_date, r.amount, r.audit_id
            FROM m_loan_accrual_reversal_alert r
            JOIN m_loan l ON l.id = r.loan_id
            WHERE r.alerted_on_utc IS NULL
            ORDER BY r.loan_id, r.accrual_date
            LIMIT ?
            """;

    private final JdbcTemplate jdbcTemplate;

    /**
     * Runs inside the closure transaction, so a rolled-back closure leaves no alert behind.
     */
    public void recordSummedReversals(final Long loanId, final LocalDate closureDate, final List<Long> reversedAccrualIds) {
        if (reversedAccrualIds.isEmpty()) {
            return;
        }
        jdbcTemplate.update(connection -> {
            final PreparedStatement statement = connection.prepareStatement(RECORD_SQL);
            statement.setObject(1, closureDate);
            statement.setLong(2, loanId);
            statement.setArray(3, connection.createArrayOf("bigint", reversedAccrualIds.toArray()));
            return statement;
        });
    }

    public List<PendingAlert> findPending(final int limit) {
        return jdbcTemplate.query(PENDING_SQL,
                (rs, rowNum) -> new PendingAlert(rs.getLong("id"), rs.getString("account_no"),
                        rs.getObject("closure_date", LocalDate.class), rs.getLong("accrual_transaction_id"),
                        rs.getObject("accrual_date", LocalDate.class), rs.getBigDecimal("amount"), rs.getObject("audit_id", Long.class)),
                limit);
    }

    public void markAlerted(final List<Long> alertIds) {
        jdbcTemplate.batchUpdate("UPDATE m_loan_accrual_reversal_alert SET alerted_on_utc = NOW() WHERE id = ?", alertIds, alertIds.size(),
                (ps, id) -> ps.setLong(1, id));
    }

    public record PendingAlert(Long id, String loanAccountNo, LocalDate closureDate, Long accrualTransactionId, LocalDate accrualDate,
            BigDecimal amount, Long auditId) {

        public String toSlackLine() {
            return String.format("Loan `%s` closed `%s` | accrual `%d` dated `%s` | reverse `%s` | audit `%s`", loanAccountNo, closureDate,
                    accrualTransactionId, accrualDate, amount.stripTrailingZeros().toPlainString(), auditId == null ? "-" : auditId);
        }
    }
}
