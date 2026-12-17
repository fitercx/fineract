package com.crediblex.fineract.portfolio.loanaccount.jobs.generateloanmonthlyaccrualsummations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loanaccount.data.LoanMonthlyAccrualData;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAudit;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAuditRepository;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.jobs.exception.JobExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

@ExtendWith(MockitoExtension.class)
class GenerateLoanMonthlyAccrualSummationsTaskletTest {

    private static final String TENANT_TIMEZONE = "Asia/Dubai";
    private static final String PERIODIC_ACCRUAL_JOB = "Add Periodic Accrual Transactions";
    private static final LocalDate BUSINESS_DATE = LocalDate.of(2027, 1, 1);
    private static final Date CUT_OFF = Date.valueOf(LocalDate.of(2027, 1, 1));

    @Mock
    private LoanMonthlyAccrualJobAuditRepository loanMonthlyAccrualJobAuditRepository;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private StepContribution stepContribution;

    @Mock
    private ChunkContext chunkContext;

    @InjectMocks
    private GenerateLoanMonthlyAccrualSummationsTasklet tasklet;

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "default", TENANT_TIMEZONE, null));
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, BUSINESS_DATE)));
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    @DisplayName("should create separate monthly accrual audit records per loan and month")
    void shouldCreateSeparateAccrualsPerMonthForSameLoan() throws Exception {
        // given
        Long loanId = 232L;
        LocalDate novemberMonthDate = LocalDate.of(2026, 11, 1);
        LocalDate decemberMonthDate = LocalDate.of(2026, 12, 1);

        LoanMonthlyAccrualData novemberAccrual = LoanMonthlyAccrualData.builder().loanId(loanId).accrualMonthDate(novemberMonthDate)
                .totalInterestAccrualDerived(new BigDecimal("100.00")).accrualTransactionIds("1,2,3").build();

        LoanMonthlyAccrualData decemberAccrual = LoanMonthlyAccrualData.builder().loanId(loanId).accrualMonthDate(decemberMonthDate)
                .totalInterestAccrualDerived(new BigDecimal("200.00")).accrualTransactionIds("4,5").build();

        givenPeriodicAccrualRuns(List.of("success"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(CUT_OFF))).thenReturn(List.of(novemberAccrual, decemberAccrual));

        // when
        tasklet.execute(stepContribution, chunkContext);

        // then
        ArgumentCaptor<LoanMonthlyAccrualJobAudit> auditCaptor = ArgumentCaptor.forClass(LoanMonthlyAccrualJobAudit.class);
        verify(loanMonthlyAccrualJobAuditRepository, times(2)).saveAndFlush(auditCaptor.capture());

        List<LoanMonthlyAccrualJobAudit> audits = auditCaptor.getAllValues();
        assertThat(audits).hasSize(2);

        LoanMonthlyAccrualJobAudit first = audits.get(0);
        LoanMonthlyAccrualJobAudit second = audits.get(1);

        // verify common fields
        assertThat(first.getLoanId()).isEqualTo(loanId);
        assertThat(second.getLoanId()).isEqualTo(loanId);

        // verify November accrual
        assertThat(first.getAccrualMonth()).isEqualTo(novemberMonthDate);
        assertThat(first.getGeneratedOnDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(first.getTotalInterestAccrualDerived()).isEqualByComparingTo("100.00");

        // verify December accrual
        assertThat(second.getAccrualMonth()).isEqualTo(decemberMonthDate);
        assertThat(second.getGeneratedOnDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(second.getTotalInterestAccrualDerived()).isEqualByComparingTo("200.00");
    }

    @Test
    @DisplayName("should do nothing when there are no unprocessed accruals")
    void shouldDoNothingWhenNoAccruals() throws Exception {
        // given
        givenPeriodicAccrualRuns(List.of("success"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(CUT_OFF))).thenReturn(Collections.emptyList());

        // when
        tasklet.execute(stepContribution, chunkContext);

        // then
        verify(loanMonthlyAccrualJobAuditRepository, never()).saveAndFlush(any());
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("should fail without summing when the last day's periodic accrual run has not finished")
    void shouldFailWhenLastDayPeriodicAccrualRunIsMissing() {
        // given
        givenPeriodicAccrualRuns(Collections.emptyList());

        // when / then
        assertThatThrownBy(() -> tasklet.execute(stepContribution, chunkContext)).isInstanceOf(JobExecutionException.class)
                .hasMessageContaining(PERIODIC_ACCRUAL_JOB).hasMessageContaining("2026-12-31");
        verify(jdbcTemplate, never()).query(anyString(), any(RowMapper.class), any(Date.class));
        verify(loanMonthlyAccrualJobAuditRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("should look for a periodic accrual run from 22:00 tenant time on the closed month's last day and sum only closed months")
    void shouldUseLastDayThresholdAndClosedMonthCutOff() throws Exception {
        // given
        givenPeriodicAccrualRuns(List.of("success"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(CUT_OFF))).thenReturn(Collections.emptyList());

        // when
        tasklet.execute(stepContribution, chunkContext);

        // then
        ArgumentCaptor<Timestamp> thresholdCaptor = ArgumentCaptor.forClass(Timestamp.class);
        verify(jdbcTemplate).queryForList(anyString(), eq(String.class), eq(PERIODIC_ACCRUAL_JOB), thresholdCaptor.capture());
        LocalDateTime expectedThreshold = LocalDateTime.of(2026, 12, 31, 22, 0).atZone(ZoneId.of(TENANT_TIMEZONE))
                .withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        assertThat(thresholdCaptor.getValue().toLocalDateTime()).isEqualTo(expectedThreshold);
        verify(jdbcTemplate).query(anyString(), any(RowMapper.class), eq(CUT_OFF));
    }

    @Test
    @DisplayName("should still sum the month when the last day's periodic accrual run finished as failed")
    void shouldProceedWhenLastDayPeriodicAccrualRunFailed() throws Exception {
        // given
        LoanMonthlyAccrualData decemberAccrual = LoanMonthlyAccrualData.builder().loanId(7L).accrualMonthDate(LocalDate.of(2026, 12, 1))
                .totalInterestAccrualDerived(new BigDecimal("50.00")).accrualTransactionIds("9").build();
        givenPeriodicAccrualRuns(List.of("failed"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(CUT_OFF))).thenReturn(List.of(decemberAccrual));

        // when
        tasklet.execute(stepContribution, chunkContext);

        // then
        verify(loanMonthlyAccrualJobAuditRepository).saveAndFlush(any(LoanMonthlyAccrualJobAudit.class));
    }

    private void givenPeriodicAccrualRuns(List<String> statuses) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), eq(PERIODIC_ACCRUAL_JOB), any(Timestamp.class))).thenReturn(statuses);
    }
}
