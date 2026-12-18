package org.apache.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.domain.ActionContext;
import org.apache.fineract.infrastructure.core.domain.FineractContext;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.jobs.exception.JobExecutionException;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class LoanAccrualJobTransactionIsolationTest {

    private final LocalDate tillDate = LocalDate.of(2026, 12, 8);
    private ThreadPoolTaskExecutor executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdown();
        }
        ThreadLocalContextUtil.reset();
    }

    @Test
    void periodicAccrualCommitsTheOtherLoansWhenOneLoanFails() throws Exception {
        final Loan badLoan = loan(6289L);
        final Loan goodLoan = loan(100L);
        final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        final ConfigurationDomainService configuration = mock(ConfigurationDomainService.class);
        when(configuration.getAccrualDateConfigForCharge()).thenReturn("due-date");
        final LoanRepositoryWrapper loans = mock(LoanRepositoryWrapper.class);
        when(loans.findLoansForPeriodicAccrual(any(), eq(tillDate), anyBoolean())).thenReturn(List.of(badLoan, goodLoan));
        when(loans.findOneWithNotFoundDetection(6289L)).thenReturn(badLoan);
        when(loans.findOneWithNotFoundDetection(100L)).thenReturn(goodLoan);

        final LoanAccrualsProcessingServiceImpl service = spy(service(loans, transactionManager, configuration));
        doThrow(new RuntimeException("meltdown")).when(service).addPeriodicAccruals(tillDate, badLoan);
        doNothing().when(service).addPeriodicAccruals(tillDate, goodLoan);

        final JobExecutionException failure = assertThrows(JobExecutionException.class, () -> service.addPeriodicAccruals(tillDate));

        assertEquals(1, failure.getCauses().size());
        verify(service).addPeriodicAccruals(tillDate, goodLoan);
        verify(transactionManager, times(2)).getTransaction(any());
        verify(transactionManager, times(1)).commit(any());
        verify(transactionManager, times(1)).rollback(any());
        verify(transactionManager, times(2))
                .getTransaction(org.mockito.ArgumentMatchers.argThat((TransactionDefinition definition) -> definition
                        .getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
    }

    @Test
    void addAccrualTransactionsCommitsTheOtherLoansWhenOneLoanFails() throws Exception {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(4);
        executor.initialize();

        final HashMap<BusinessDateType, LocalDate> businessDates = new HashMap<>();
        businessDates.put(BusinessDateType.BUSINESS_DATE, tillDate);
        ThreadLocalContextUtil.init(FineractContext.builder().contextHolder("default")
                .tenantContext(new FineractPlatformTenant(1L, "default", "default", "UTC", null)).businessDateContext(businessDates)
                .actionContext(ActionContext.DEFAULT).build());

        final Loan badLoan = loan(6289L);
        final Loan goodLoan = loan(100L);
        final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        final ConfigurationDomainService configuration = mock(ConfigurationDomainService.class);
        when(configuration.getAccrualDateConfigForCharge()).thenReturn("due-date");
        final LoanRepositoryWrapper loans = mock(LoanRepositoryWrapper.class);
        when(loans.findLoansForAddAccrual(any(), eq(tillDate), anyBoolean())).thenReturn(List.of(badLoan, goodLoan));
        when(loans.findOneWithNotFoundDetection(6289L)).thenReturn(badLoan);
        when(loans.findOneWithNotFoundDetection(100L)).thenReturn(goodLoan);

        final LoanAccrualsProcessingServiceImpl service = spy(service(loans, transactionManager, configuration));
        doThrow(new RuntimeException("meltdown")).when(service).addAccruals(eq(badLoan), eq(tillDate), eq(false), eq(false), eq(true),
                anyBoolean());
        doNothing().when(service).addAccruals(eq(goodLoan), eq(tillDate), eq(false), eq(false), eq(true), anyBoolean());

        assertThrows(JobExecutionException.class, () -> service.addAccruals(tillDate));

        verify(service).addAccruals(eq(goodLoan), eq(tillDate), eq(false), eq(false), eq(true), anyBoolean());
        verify(transactionManager, times(1)).commit(any());
        verify(transactionManager, times(1)).rollback(any());
    }

    private Loan loan(final long id) {
        final Loan loan = mock(Loan.class);
        when(loan.getId()).thenReturn(id);
        return loan;
    }

    private LoanAccrualsProcessingServiceImpl service(final LoanRepositoryWrapper loans,
            final PlatformTransactionManager transactionManager, final ConfigurationDomainService configuration) {
        return new LoanAccrualsProcessingServiceImpl(null, null, configuration, loans, null, null, null, null, executor,
                new TransactionTemplate(transactionManager), null);
    }
}
