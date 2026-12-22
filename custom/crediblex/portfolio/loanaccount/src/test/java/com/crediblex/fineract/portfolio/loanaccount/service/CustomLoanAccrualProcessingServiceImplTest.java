package com.crediblex.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.loanaccount.data.AccrualChargeData;
import org.apache.fineract.portfolio.loanaccount.data.AccrualPeriodData;
import org.apache.fineract.portfolio.loanaccount.data.AccrualPeriodsData;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanChargePaidBy;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class CustomLoanAccrualProcessingServiceImplTest {

    private static final LocalDate TILL_DATE = LocalDate.of(2026, 12, 8);
    private static final BigDecimal OLD_ACCRUED = new BigDecimal("11.47");
    private static final BigDecimal REPRICED = new BigDecimal("5.12");

    private final MonetaryCurrency currency = new MonetaryCurrency("AED", 2, 0);

    @BeforeEach
    void setUp() {
        final HashMap<BusinessDateType, LocalDate> businessDates = new HashMap<>();
        businessDates.put(BusinessDateType.BUSINESS_DATE, TILL_DATE);
        ThreadLocalContextUtil.setBusinessDates(businessDates);
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "default", "UTC", null));
        final ConfigurationDomainService configuration = mock(ConfigurationDomainService.class);
        when(configuration.getRoundingMode()).thenReturn(BigDecimal.ROUND_HALF_UP);
        final MoneyHelper moneyHelper = new MoneyHelper();
        ReflectionTestUtils.setField(moneyHelper, "configurationDomainService", configuration);
        moneyHelper.initialize();
    }

    @Test
    void periodicAccrualPostsNewLpiAndAdjustsOverAccruedChargesSeparately() {
        final AccrualPeriodsData periods = new AccrualPeriodsData(currency);
        final LocalDate dueDate = LocalDate.of(2026, 11, 26);
        final AccrualPeriodData period = new AccrualPeriodData(2, false, LocalDate.of(2026, 11, 1), dueDate);
        final Loan loan = mock(Loan.class);
        for (int i = 0; i < 4; i++) {
            period.addCharge(penalty(100L + i, REPRICED, OLD_ACCRUED));
            final LoanCharge overAccrued = charge(100L + i);
            when(loan.fetchLoanChargesById(100L + i)).thenReturn(overAccrued);
        }
        for (int i = 0; i < 8; i++) {
            period.addCharge(penalty(200L + i, REPRICED, BigDecimal.ZERO));
            final LoanCharge unaccrued = charge(200L + i);
            when(loan.fetchLoanChargesById(200L + i)).thenReturn(unaccrued);
        }
        periods.addPeriod(period);

        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        when(installment.getInstallmentNumber()).thenReturn(2);
        when(installment.getDueDate()).thenReturn(LocalDate.of(2026, 12, 31));
        when(installment.getLoan()).thenReturn(loan);
        final LoanProductRelatedDetail product = mock(LoanProductRelatedDetail.class);
        when(product.getCurrency()).thenReturn(currency);
        when(loan.isOpen()).thenReturn(true);
        when(loan.isNpa()).thenReturn(false);
        when(loan.isChargedOff()).thenReturn(false);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        when(loan.isFactorRateEnabled()).thenReturn(false);
        when(loan.isProgressiveSchedule()).thenReturn(false);
        when(loan.getLoanInterestRecalculationDetails()).thenReturn(null);
        when(loan.getLoanTransactions()).thenReturn(List.of());
        when(loan.getLastLoanRepaymentScheduleInstallment()).thenReturn(installment);
        when(loan.getLoanProductRelatedDetail()).thenReturn(product);
        when(loan.getCurrency()).thenReturn(currency);
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.fetchRepaymentScheduleInstallment(2)).thenReturn(installment);

        final ExternalIdFactory externalIdFactory = mock(ExternalIdFactory.class);
        when(externalIdFactory.create()).thenReturn(ExternalId.empty());
        final LoanTransactionRepository repository = mock(LoanTransactionRepository.class);
        when(repository.saveAll(anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        final FixedPeriodsAccrualService service = new FixedPeriodsAccrualService(externalIdFactory, repository, periods);
        service.post(loan, TILL_DATE);

        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<LoanTransaction>> postedCaptor = ArgumentCaptor.forClass(List.class);
        verify(repository).saveAll(postedCaptor.capture());
        final List<LoanTransaction> posted = postedCaptor.getValue();

        assertEquals(2, posted.size());
        final LoanTransaction accrual = posted.stream().filter(LoanTransaction::isAccrual).findFirst().orElseThrow();
        final LoanTransaction adjustment = posted.stream().filter(LoanTransaction::isAccrualAdjustment).findFirst().orElseThrow();
        assertEquals(LoanTransactionType.ACCRUAL, accrual.getTypeOf());
        assertEquals(dueDate, accrual.getTransactionDate());
        assertEquals(TILL_DATE, adjustment.getTransactionDate());
        assertEquals(0, new BigDecimal("40.96").compareTo(accrual.getPenaltyChargesPortion()));
        assertEquals(0, accrual.getPenaltyChargesPortion().compareTo(paidBySum(accrual)));
        assertEquals(8, accrual.getLoanChargesPaid().size());
        assertEquals(0, new BigDecimal("25.40").compareTo(adjustment.getPenaltyChargesPortion()));
        assertEquals(0, adjustment.getPenaltyChargesPortion().compareTo(paidBySum(adjustment)));
        assertEquals(4, adjustment.getLoanChargesPaid().size());
    }

    private static BigDecimal paidBySum(final LoanTransaction transaction) {
        return transaction.getLoanChargesPaid().stream().map(LoanChargePaidBy::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private AccrualChargeData penalty(final long chargeId, final BigDecimal accruable, final BigDecimal accrued) {
        return new AccrualChargeData(chargeId, null, true).setChargeAccruable(Money.of(currency, accruable))
                .setChargeAccrued(Money.of(currency, accrued));
    }

    private LoanCharge charge(final long chargeId) {
        final LoanCharge charge = mock(LoanCharge.class);
        when(charge.getId()).thenReturn(chargeId);
        when(charge.isPenaltyCharge()).thenReturn(true);
        when(charge.getLoanChargePaidBySet()).thenReturn(new HashSet<>());
        return charge;
    }

    private static final class FixedPeriodsAccrualService extends CustomLoanAccrualProcessingServiceImpl {

        private final AccrualPeriodsData periods;

        private FixedPeriodsAccrualService(final ExternalIdFactory externalIdFactory, final LoanTransactionRepository repository,
                final AccrualPeriodsData periods) {
            super(externalIdFactory, null, null, null, null, null, repository, null, null, null, null, null);
            this.periods = periods;
        }

        void post(final Loan loan, final LocalDate tillDate) {
            addAccruals(loan, tillDate, true, false, false, true);
        }

        @Override
        protected AccrualPeriodsData calculateAccrualAmounts(final Loan loan, final LocalDate tillDate, final boolean periodic,
                final boolean isFinal, final boolean chargeOnDueDate) {
            return periods;
        }
    }
}
