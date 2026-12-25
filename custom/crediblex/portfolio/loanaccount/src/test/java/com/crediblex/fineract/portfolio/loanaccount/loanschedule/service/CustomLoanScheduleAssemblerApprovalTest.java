package com.crediblex.fineract.portfolio.loanaccount.loanschedule.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loanaccount.domain.LoanLineOfCreditParamsRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.organisation.holiday.domain.HolidayRepository;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrencyRepositoryWrapper;
import org.apache.fineract.organisation.workingdays.domain.WorkingDaysRepositoryWrapper;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository;
import org.apache.fineract.portfolio.calendar.domain.CalendarRepository;
import org.apache.fineract.portfolio.client.domain.ClientRepositoryWrapper;
import org.apache.fineract.portfolio.floatingrates.service.FloatingRatesReadPlatformService;
import org.apache.fineract.portfolio.group.domain.GroupRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.api.LoanApiConstants;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.AprCalculator;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleGeneratorFactory;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.PaymentPeriodsInOneYearCalculator;
import org.apache.fineract.portfolio.loanaccount.serialization.VariableLoanScheduleFromApiJsonValidator;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualsProcessingService;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeService;
import org.apache.fineract.portfolio.loanaccount.service.LoanDisbursementDetailsAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanDisbursementService;
import org.apache.fineract.portfolio.loanaccount.service.LoanProductRelatedDetailUpdateUtil;
import org.apache.fineract.portfolio.loanaccount.service.LoanScheduleService;
import org.apache.fineract.portfolio.loanaccount.service.LoanUtilService;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRepository;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CustomLoanScheduleAssemblerApprovalTest {

    @Mock
    private LoanRepositoryWrapper loanRepositoryWrapper;
    @Mock
    private LoanLifecycleStateMachine defaultLoanLifecycleStateMachine;
    @Mock
    private LoanAccrualsProcessingService loanAccrualsProcessingService;
    @Mock
    private LoanDisbursementService loanDisbursementService;
    @Mock
    private LoanChargeService loanChargeService;
    @Mock
    private LoanScheduleService loanScheduleService;
    @Mock
    private LoanUtilService loanUtilService;
    @Mock
    private LoanLineOfCreditParamsRepository loanLineOfCreditParamsRepository;
    @Mock
    private LineOfCreditRepositoryWrapper lineOfCreditRepositoryWrapper;

    private CustomLoanScheduleAssembler assembler;

    @BeforeEach
    void setUp() {
        assembler = new CustomLoanScheduleAssembler(mock(FromJsonHelper.class), mock(LoanProductRepository.class),
                mock(ApplicationCurrencyRepositoryWrapper.class), mock(LoanChargeAssembler.class), mock(LoanScheduleGeneratorFactory.class),
                mock(AprCalculator.class), mock(CalendarRepository.class), mock(HolidayRepository.class),
                mock(ConfigurationDomainService.class), mock(ClientRepositoryWrapper.class), mock(GroupRepositoryWrapper.class),
                mock(WorkingDaysRepositoryWrapper.class), mock(FloatingRatesReadPlatformService.class),
                mock(VariableLoanScheduleFromApiJsonValidator.class), mock(CalendarInstanceRepository.class), loanUtilService,
                mock(LoanDisbursementDetailsAssembler.class), loanRepositoryWrapper, defaultLoanLifecycleStateMachine,
                loanAccrualsProcessingService, loanDisbursementService, loanChargeService, loanScheduleService,
                mock(LoanProductRelatedDetailUpdateUtil.class), mock(PaymentPeriodsInOneYearCalculator.class),
                loanLineOfCreditParamsRepository, lineOfCreditRepositoryWrapper);
    }

    @Test
    void assembleLoanApprovalRecalculatesNetDisbursalWhenFeeRemoved() {
        final Long loanId = 100L;
        final BigDecimal principal = new BigDecimal("3700000.00");
        final BigDecimal staleNetDisbursal = new BigDecimal("3622300.00");

        Loan loan = mock(Loan.class);
        LoanProductRelatedDetail detail = mock(LoanProductRelatedDetail.class);
        when(loan.getStatus()).thenReturn(LoanStatus.APPROVED);
        when(loan.getLoanRepaymentScheduleDetail()).thenReturn(detail);
        when(loan.getApprovedPrincipal()).thenReturn(principal);
        when(loanRepositoryWrapper.findOneWithNotFoundDetection(loanId, true)).thenReturn(loan);
        when(loanLineOfCreditParamsRepository.findByLoanId(loanId)).thenReturn(Optional.empty());

        final BigDecimal[] storedNet = { staleNetDisbursal };
        when(loan.getNetDisbursalAmount()).thenAnswer(inv -> storedNet[0]);
        doAnswer(inv -> {
            BigDecimal adjusted = inv.getArgument(0);
            // Fee removed -> charges due at disbursement = 0
            storedNet[0] = adjusted.subtract(BigDecimal.ZERO);
            return null;
        }).when(loan).adjustNetDisbursalAmount(any(BigDecimal.class));

        JsonCommand command = mock(JsonCommand.class);
        when(command.arrayOfParameterNamed(LoanApiConstants.disbursementDataParameterName)).thenReturn(null);
        when(command.localDateValueOfParameterNamed(LoanApiConstants.approvedOnDateParameterName)).thenReturn(LocalDate.of(2026, 12, 25));
        when(command.stringValueOfParameterNamed(LoanApiConstants.approvedOnDateParameterName)).thenReturn("25 December 2026");
        when(command.localDateValueOfParameterNamed(LoanApiConstants.expectedDisbursementDateParameterName)).thenReturn(null);
        when(command.bigDecimalValueOfParameterNamed(LoanApiConstants.approvedLoanAmountParameterName)).thenReturn(principal);
        when(command.locale()).thenReturn("en");
        when(command.dateFormat()).thenReturn("dd MMMM yyyy");

        Pair<Loan, Map<String, Object>> result = assembler.assembleLoanApproval(mock(AppUser.class), command, loanId);

        verify(loanChargeService).recalculateAllCharges(loan);
        verify(loan).adjustNetDisbursalAmount(eq(principal));
        assertThat(result.getLeft().getNetDisbursalAmount()).isEqualByComparingTo(principal);
        assertThat((BigDecimal) result.getRight().get(LoanApiConstants.disbursementNetDisbursalAmountParameterName))
                .isEqualByComparingTo(principal);
    }

    @Test
    void assembleLoanApprovalRecalculatesNetDisbursalWhenFeePresent() {
        final Long loanId = 101L;
        final BigDecimal principal = new BigDecimal("3700000.00");
        final BigDecimal fee = new BigDecimal("77700.00");
        final BigDecimal expectedNet = new BigDecimal("3622300.00");

        Loan loan = mock(Loan.class);
        LoanProductRelatedDetail detail = mock(LoanProductRelatedDetail.class);
        when(loan.getStatus()).thenReturn(LoanStatus.APPROVED);
        when(loan.getLoanRepaymentScheduleDetail()).thenReturn(detail);
        when(loan.getApprovedPrincipal()).thenReturn(principal);
        when(loanRepositoryWrapper.findOneWithNotFoundDetection(loanId, true)).thenReturn(loan);
        when(loanLineOfCreditParamsRepository.findByLoanId(loanId)).thenReturn(Optional.empty());

        final BigDecimal[] storedNet = { principal };
        when(loan.getNetDisbursalAmount()).thenAnswer(inv -> storedNet[0]);
        doAnswer(inv -> {
            BigDecimal adjusted = inv.getArgument(0);
            storedNet[0] = adjusted.subtract(fee);
            return null;
        }).when(loan).adjustNetDisbursalAmount(any(BigDecimal.class));

        JsonCommand command = mock(JsonCommand.class);
        when(command.arrayOfParameterNamed(LoanApiConstants.disbursementDataParameterName)).thenReturn(null);
        when(command.localDateValueOfParameterNamed(LoanApiConstants.approvedOnDateParameterName)).thenReturn(LocalDate.of(2026, 12, 25));
        when(command.stringValueOfParameterNamed(LoanApiConstants.approvedOnDateParameterName)).thenReturn("25 December 2026");
        when(command.localDateValueOfParameterNamed(LoanApiConstants.expectedDisbursementDateParameterName)).thenReturn(null);
        when(command.bigDecimalValueOfParameterNamed(LoanApiConstants.approvedLoanAmountParameterName)).thenReturn(principal);
        when(command.locale()).thenReturn("en");
        when(command.dateFormat()).thenReturn("dd MMMM yyyy");

        Pair<Loan, Map<String, Object>> result = assembler.assembleLoanApproval(mock(AppUser.class), command, loanId);

        verify(loanChargeService).recalculateAllCharges(loan);
        verify(loan).adjustNetDisbursalAmount(eq(principal));
        assertThat(result.getLeft().getNetDisbursalAmount()).isEqualByComparingTo(expectedNet);
        assertThat((BigDecimal) result.getRight().get(LoanApiConstants.disbursementNetDisbursalAmountParameterName))
                .isEqualByComparingTo(expectedNet);
    }
}
