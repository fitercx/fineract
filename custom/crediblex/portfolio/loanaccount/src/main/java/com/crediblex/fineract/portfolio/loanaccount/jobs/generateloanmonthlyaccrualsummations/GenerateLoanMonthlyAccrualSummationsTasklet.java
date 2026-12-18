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
package com.crediblex.fineract.portfolio.loanaccount.jobs.generateloanmonthlyaccrualsummations;

import com.crediblex.fineract.portfolio.loanaccount.data.LoanMonthlyAccrualData;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAudit;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAuditRepository;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.jobs.exception.JobExecutionException;
import org.apache.fineract.infrastructure.jobs.service.JobName;
import org.apache.fineract.infrastructure.jobs.service.SchedulerServiceConstants;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.NonNull;

@Slf4j
@RequiredArgsConstructor
public class GenerateLoanMonthlyAccrualSummationsTasklet implements Tasklet {

    private final LoanMonthlyAccrualJobAuditRepository loanMonthlyAccrualJobAuditRepository;
    private final JdbcTemplate jdbcTemplate;

    /**
     * Earliest tenant wall-clock time on the previous month's last day at which an Add Periodic Accrual Transactions
     * run counts as having accrued that day (the job is scheduled at 22:32 UAE).
     */
    static final LocalTime PERIODIC_ACCRUAL_EARLIEST_START = LocalTime.of(22, 0);

    @Override
    public RepeatStatus execute(@NonNull final StepContribution contribution, @NonNull final ChunkContext chunkContext) throws Exception {
        final LocalDate cutOffDate = DateUtils.getBusinessLocalDate().withDayOfMonth(1);
        this.ensureLastDayPeriodicAccrualRunFinished(cutOffDate.minusDays(1));
        final Collection<LoanMonthlyAccrualData> LoanMonthlyAccrualList = this.retrieveLoanMonthlyAccrualSummaries(cutOffDate);
        log.info("Total Loan Monthly Accrual Summations to be processed: {}", LoanMonthlyAccrualList.size());
        if (!LoanMonthlyAccrualList.isEmpty()) {
            final List<Throwable> exceptions = new ArrayList<>();
            for (final LoanMonthlyAccrualData loanMonthlyAccrualData : LoanMonthlyAccrualList) {
                log.info("Processing Loan Monthly Accrual Summation for Loan ID: {} with Total Interest Accrual Derived: {}",
                        loanMonthlyAccrualData.getLoanId(), loanMonthlyAccrualData.getTotalInterestAccrualDerived());
                try {
                    final LocalDate accrualMonthDate = loanMonthlyAccrualData.getAccrualMonthDate();
                    final LocalDate generatedOnDate = accrualMonthDate.withDayOfMonth(accrualMonthDate.lengthOfMonth());
                    final LoanMonthlyAccrualJobAudit loanMonthlyAccrualJobAudit = LoanMonthlyAccrualJobAudit.createNew(
                            loanMonthlyAccrualData.getLoanId(), loanMonthlyAccrualData.getAccrualTransactionIds(),
                            loanMonthlyAccrualData.getTotalInterestAccrualDerived(), false, generatedOnDate, accrualMonthDate);
                    this.loanMonthlyAccrualJobAuditRepository.saveAndFlush(loanMonthlyAccrualJobAudit);
                    this.updateLoanTransactionsAsProcessed(loanMonthlyAccrualData.getAccrualTransactionIds());
                    log.info("Successfully processed Loan Monthly Accrual Summation for Loan ID: {} ", loanMonthlyAccrualData.getLoanId());
                } catch (final Exception e) {
                    log.error("Error while processing monthly accrual summations for loan with ID {} ", loanMonthlyAccrualData.getLoanId(),
                            e);
                    exceptions.add(e);
                }
            }
            if (!exceptions.isEmpty()) {
                throw new JobExecutionException(exceptions);
            }
        }
        return RepeatStatus.FINISHED;
    }

    private void updateLoanTransactionsAsProcessed(final String accrualTransactionIds) {
        final Long[] loanIDs = Stream.of(accrualTransactionIds.split(",")).map(Long::valueOf).toArray(Long[]::new);
        final String placeholders = String.join(",", Collections.nCopies(loanIDs.length, "?"));
        final String sql = "UPDATE m_loan_transaction SET is_processed_by_monthly_job = TRUE WHERE id IN (" + placeholders + ")";
        this.jdbcTemplate.update(sql, (Object[]) loanIDs);
    }

    private void ensureLastDayPeriodicAccrualRunFinished(final LocalDate lastDayOfClosedMonth) throws JobExecutionException {
        final LocalDateTime earliestStart = lastDayOfClosedMonth.atTime(PERIODIC_ACCRUAL_EARLIEST_START)
                .atZone(DateUtils.getDateTimeZoneOfTenant()).withZoneSameInstant(DateUtils.getSystemZoneId()).toLocalDateTime();
        final String sql = """
                SELECT h.status
                FROM job_run_history h
                JOIN job j ON j.id = h.job_id
                WHERE j.name = ?
                    AND h.end_time IS NOT NULL
                    AND h.start_time >= ?
                ORDER BY h.start_time DESC
                """;
        final List<String> statuses = jdbcTemplate.queryForList(sql, String.class, JobName.ADD_PERIODIC_ACCRUAL_ENTRIES.toString(),
                Timestamp.valueOf(earliestStart));
        if (statuses.isEmpty()) {
            final String message = "No finished '" + JobName.ADD_PERIODIC_ACCRUAL_ENTRIES + "' run started on or after "
                    + lastDayOfClosedMonth + " " + PERIODIC_ACCRUAL_EARLIEST_START + " (tenant time). Run it for " + lastDayOfClosedMonth
                    + ", then re-run this job.";
            throw new JobExecutionException(message, List.of(new IllegalStateException(message)));
        }
        if (!SchedulerServiceConstants.STATUS_SUCCESS.equalsIgnoreCase(statuses.get(0))) {
            log.warn("Latest '{}' run for {} finished with status '{}'; loans it failed on are missing that day's accrual and will be"
                    + " summed in a later run", JobName.ADD_PERIODIC_ACCRUAL_ENTRIES, lastDayOfClosedMonth, statuses.get(0));
        }
    }

    private List<LoanMonthlyAccrualData> retrieveLoanMonthlyAccrualSummaries(final LocalDate cutOffDate) {
        final String sql = """
                SELECT
                    mlt.loan_id AS "loanId",
                    date_trunc('month', mlt.transaction_date)::date AS "accrualMonth",
                    SUM(mlt.interest_portion_derived) AS "totalInterestAccrualDerived",
                    STRING_AGG(mlt.id::TEXT, ',' ORDER BY mlt.id) AS "accrualTransactionIds"
                FROM m_loan_transaction mlt
                WHERE mlt.transaction_type_enum = 10
                    AND COALESCE(mlt.interest_portion_derived, 0) > 0
                    AND mlt.is_reversed = FALSE
                    AND COALESCE(mlt.is_processed_by_monthly_job, FALSE) = FALSE
                    AND mlt.transaction_date < ?
                GROUP BY mlt.loan_id, date_trunc('month', mlt.transaction_date)
                ORDER BY mlt.loan_id, "accrualMonth"
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> LoanMonthlyAccrualData.builder().loanId(rs.getLong("loanId"))
                .accrualMonthDate(rs.getDate("accrualMonth").toLocalDate()).accrualTransactionIds(rs.getString("accrualTransactionIds"))
                .totalInterestAccrualDerived(rs.getBigDecimal("totalInterestAccrualDerived")).build(), Date.valueOf(cutOffDate));
    }
}
