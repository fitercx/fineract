package com.crediblex.fineract.portfolio.loanaccount.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loanaccount.domain.LoanLineOfCreditParamsRepository;
import com.crediblex.fineract.portfolio.loc.charge.domain.LineOfCreditLoanBuyerSupplierDetailRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditApprovedBuyersRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.service.LineOfCreditBalanceUpdateService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.dataqueries.service.EntityDatatableChecksWritePlatformService;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.account.domain.AccountAssociationsRepository;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository;
import org.apache.fineract.portfolio.calendar.domain.CalendarRepository;
import org.apache.fineract.portfolio.calendar.service.CalendarReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.api.LoanApiConstants;
import org.apache.fineract.portfolio.loanaccount.domain.GLIMAccountInfoRepository;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleTransactionProcessorFactory;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.loanschedule.service.LoanScheduleAssembler;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanApplicationTransitionValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanApplicationValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanDownPaymentTransactionValidator;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualsProcessingService;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanScheduleService;
import org.apache.fineract.portfolio.loanaccount.service.LoanUtilService;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepositoryWrapper;
import org.apache.fineract.portfolio.savings.service.GSIMReadPlatformService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CustomLoanApplicationWritePlatformServiceModifyTest {

    @Mock
    private LoanApplicationValidator loanApplicationValidator;
    @Mock
    private LoanRepositoryWrapper loanRepositoryWrapper;
    @Mock
    private LoanAssembler loanAssembler;
    @Mock
    private LoanRepository loanRepository;
    @Mock
    private CalendarInstanceRepository calendarInstanceRepository;
    @Mock
    private AccountAssociationsRepository accountAssociationsRepository;
    @Mock
    private LoanLineOfCreditParamsRepository loanLocParamsRepository;

    private CustomLoanApplicationWritePlatformServiceJpaRepositoryImpl service;

    @BeforeEach
    void setUp() {
        service = new CustomLoanApplicationWritePlatformServiceJpaRepositoryImpl(mock(PlatformSecurityContext.class),
                mock(LoanApplicationTransitionValidator.class), loanApplicationValidator, loanRepositoryWrapper, mock(NoteRepository.class),
                loanAssembler, mock(LoanRepaymentScheduleTransactionProcessorFactory.class), mock(CalendarRepository.class),
                calendarInstanceRepository, mock(SavingsAccountRepositoryWrapper.class), accountAssociationsRepository,
                mock(BusinessEventNotifierService.class), mock(LoanScheduleAssembler.class), mock(LoanUtilService.class),
                mock(CalendarReadPlatformService.class), mock(EntityDatatableChecksWritePlatformService.class),
                mock(GLIMAccountInfoRepository.class), loanRepository, mock(GSIMReadPlatformService.class),
                mock(LoanLifecycleStateMachine.class), mock(LoanAccrualsProcessingService.class),
                mock(LoanDownPaymentTransactionValidator.class), mock(LoanScheduleService.class), mock(BusinessEventNotifierService.class),
                loanLocParamsRepository, mock(FromJsonHelper.class), mock(LineOfCreditRepositoryWrapper.class),
                mock(LineOfCreditApprovedBuyersRepository.class), mock(LineOfCreditLoanBuyerSupplierDetailRepository.class),
                mock(ConfigurationDomainService.class), mock(LineOfCreditBalanceUpdateService.class));
    }

    @Test
    void modifyApplicationRecalculatesNetDisbursalWhenProcessingFeeRemovedOrZero() {
        final Long loanId = 200L;
        final BigDecimal principal = new BigDecimal("3700000.00");
        final BigDecimal staleNetDisbursal = new BigDecimal("3622300.00");

        Loan loan = mock(Loan.class);
        Money principalMoney = mock(Money.class);
        LoanProduct loanProduct = mock(LoanProduct.class);
        when(principalMoney.getAmount()).thenReturn(principal);
        when(loan.getPrincipal()).thenReturn(principalMoney);
        when(loan.getSubmittedOnDate()).thenReturn(LocalDate.of(2026, 12, 20));
        when(loan.getApprovedPrincipal()).thenReturn(principal);
        when(loan.getLoanProduct()).thenReturn(loanProduct);
        when(loanProduct.isFactorRateProductEnabled()).thenReturn(false);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getId()).thenReturn(loanId);
        when(loanRepositoryWrapper.findOneWithNotFoundDetection(loanId, true)).thenReturn(loan);
        when(loanRepository.saveAndFlush(loan)).thenReturn(loan);

        final BigDecimal[] storedNet = { staleNetDisbursal };
        when(loan.getNetDisbursalAmount()).thenAnswer(inv -> storedNet[0]);
        doAnswer(inv -> {
            BigDecimal adjusted = inv.getArgument(0);
            // Fee removed or set to 0 -> charges due at disbursement = 0
            storedNet[0] = adjusted.subtract(BigDecimal.ZERO);
            return null;
        }).when(loan).adjustNetDisbursalAmount(any(BigDecimal.class));

        JsonCommand command = mock(JsonCommand.class);
        Map<String, Object> changes = new HashMap<>();
        when(loanAssembler.updateFrom(command, loan)).thenReturn(changes);
        when(command.bigDecimalValueOfParameterNamed(LoanApiConstants.FACTOR_RATE_PARAM_NAME)).thenReturn(null);
        when(command.stringValueOfParameterNamed("submittedOnNote")).thenReturn(null);
        when(command.longValueOfParameterNamed("calendarId")).thenReturn(null);
        when(command.parameterExists(LoanApiConstants.linkAccountIdParameterName)).thenReturn(true);
        when(command.longValueOfParameterNamed(LoanApiConstants.linkAccountIdParameterName)).thenReturn(null);
        when(accountAssociationsRepository.findByLoanIdAndType(eq(loanId), any())).thenReturn(null);

        service.modifyApplication(loanId, command);

        verify(loan).adjustNetDisbursalAmount(eq(principal));
        assertThat(loan.getNetDisbursalAmount()).isEqualByComparingTo(principal);
    }
}
