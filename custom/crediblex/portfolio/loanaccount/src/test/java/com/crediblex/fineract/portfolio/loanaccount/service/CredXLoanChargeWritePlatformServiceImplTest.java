package com.crediblex.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.crediblex.fineract.portfolio.loanaccount.mapper.CustomLoanAccountingBridgeMapper;
import com.crediblex.fineract.portfolio.loanaccount.repository.CustomLoanChargeRepository;
import com.google.gson.JsonArray;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.event.business.domain.loan.charge.LoanDeleteChargeBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.account.data.PortfolioAccountData;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetailRepository;
import org.apache.fineract.portfolio.account.service.AccountAssociationsReadPlatformService;
import org.apache.fineract.portfolio.account.service.AccountTransfersWritePlatformService;
import org.apache.fineract.portfolio.charge.domain.Charge;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.charge.domain.ChargeRepositoryWrapper;
import org.apache.fineract.portfolio.charge.exception.LoanChargeCannotBeDeletedException;
import org.apache.fineract.portfolio.charge.exception.LoanChargeCannotBeWaivedException;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeLoanTransactionDTO;
import org.apache.fineract.portfolio.loanaccount.data.LoanChargePaidByData;
import org.apache.fineract.portfolio.loanaccount.data.ScheduleGeneratorDTO;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountDomainService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanInstallmentCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.loanaccount.mapper.LoanAccountingBridgeMapper;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeApiJsonValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanDownPaymentTransactionValidator;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualTransactionBusinessEventService;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualsProcessingService;
import org.apache.fineract.portfolio.loanaccount.service.LoanArrearsAgingService;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.service.LoanScheduleService;
import org.apache.fineract.portfolio.loanaccount.service.LoanUtilService;
import org.apache.fineract.portfolio.loanaccount.service.LoanWritePlatformService;
import org.apache.fineract.portfolio.loanaccount.service.ReprocessLoanTransactionsService;
import org.apache.fineract.portfolio.loanaccount.service.adjustment.LoanAdjustmentService;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDetailWritePlatformService;
import org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadPlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CredXLoanChargeWritePlatformServiceImplTest {

    private static final Long LOAN_ID = 1L;
    private static final Long LOAN_CHARGE_ID = 2L;
    private static final String CURRENCY_CODE = "USD";
    private static final LocalDate BUSINESS_DATE = LocalDate.of(2024, 1, 15);
    private static final BigDecimal ADJUSTMENT_AMOUNT = new BigDecimal("100.00");
    private static final String EXTERNAL_ID_VALUE = "ext-123";
    private static final String LOCALE = "en";
    private static final String NOTE_TEXT = "Test note";

    @Test
    void laterOverdueOccurrenceUsesEffectiveDateInsteadOfOriginalEmiLink() {
        final LoanRepaymentScheduleInstallment june = mock(LoanRepaymentScheduleInstallment.class);
        final LoanRepaymentScheduleInstallment july = mock(LoanRepaymentScheduleInstallment.class);
        final LoanOverdueInstallmentCharge originalEmiLink = mock(LoanOverdueInstallmentCharge.class);
        final LoanCharge overdueCharge = mock(LoanCharge.class);

        when(june.getInstallmentNumber()).thenReturn(1);
        when(june.getFromDate()).thenReturn(LocalDate.of(2026, 5, 21));
        when(june.getDueDate()).thenReturn(LocalDate.of(2026, 6, 22));
        when(july.getInstallmentNumber()).thenReturn(2);
        when(july.getFromDate()).thenReturn(LocalDate.of(2026, 6, 22));
        when(july.getDueDate()).thenReturn(LocalDate.of(2026, 7, 21));
        when(overdueCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(overdueCharge.getDueLocalDate()).thenReturn(LocalDate.of(2026, 6, 23));
        when(overdueCharge.getOverdueInstallmentCharge()).thenReturn(originalEmiLink);
        when(originalEmiLink.getInstallment()).thenReturn(june);
        when(originalEmiLink.getFrequencyNumber()).thenReturn(2);

        final Integer resolved = ReflectionTestUtils.invokeMethod(credXLoanChargeWritePlatformService,
                "resolveInstallmentNumberForOverdueCharge", overdueCharge, List.of(june, july));

        assertEquals(2, resolved);
    }

    @Test
    void legacyFirstOverdueOccurrenceStaysOnOriginalEmiWhenEffectiveDateIsOneDayLate() {
        final LoanRepaymentScheduleInstallment june = mock(LoanRepaymentScheduleInstallment.class);
        final LoanRepaymentScheduleInstallment july = mock(LoanRepaymentScheduleInstallment.class);
        final LoanOverdueInstallmentCharge originalEmiLink = mock(LoanOverdueInstallmentCharge.class);
        final LoanCharge overdueCharge = mock(LoanCharge.class);

        when(june.getInstallmentNumber()).thenReturn(1);
        when(june.getFromDate()).thenReturn(LocalDate.of(2026, 5, 21));
        when(june.getDueDate()).thenReturn(LocalDate.of(2026, 6, 22));
        when(july.getInstallmentNumber()).thenReturn(2);
        when(july.getFromDate()).thenReturn(LocalDate.of(2026, 6, 22));
        when(july.getDueDate()).thenReturn(LocalDate.of(2026, 7, 21));
        when(overdueCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(overdueCharge.getDueLocalDate()).thenReturn(LocalDate.of(2026, 6, 23));
        when(overdueCharge.getOverdueInstallmentCharge()).thenReturn(originalEmiLink);
        when(originalEmiLink.getInstallment()).thenReturn(june);
        when(originalEmiLink.getFrequencyNumber()).thenReturn(1);

        final Integer resolved = ReflectionTestUtils.invokeMethod(credXLoanChargeWritePlatformService,
                "resolveInstallmentNumberForOverdueCharge", overdueCharge, List.of(june, july));

        assertEquals(1, resolved);
    }

    @Mock
    private JsonCommand jsonCommand;

    @Mock
    private LoanChargeApiJsonValidator loanChargeApiJsonValidator;

    @Mock
    private ExternalIdFactory externalIdFactory;

    @Mock
    private LoanAssembler loanAssembler;

    @Mock
    private PaymentDetailWritePlatformService paymentDetailWritePlatformService;

    @Mock
    private BusinessEventNotifierService businessEventNotifierService;

    @Mock
    private NoteRepository noteRepository;

    @Mock
    private LoanChargeRepository loanChargeRepository;

    @Mock
    private LoanAccountService loanAccountService;

    @Mock
    private LoanChargeValidator loanChargeValidator;

    @Mock
    private LoanLifecycleStateMachine defaultLoanLifecycleStateMachine;

    @Mock
    private LoanAccrualsProcessingService loanAccrualsProcessingService;

    @Mock
    private LoanAccrualTransactionBusinessEventService loanAccrualTransactionBusinessEventService;

    @Mock
    private Loan loan;

    @Mock
    private LoanCharge loanCharge;

    @Mock
    private LoanTransaction loanTransaction;

    @Mock
    private ExternalId externalId;

    @Mock
    private MonetaryCurrency monetaryCurrency;

    @Mock
    private ChargeRepositoryWrapper chargeRepository;

    @Mock
    private LoanTransactionRepository loanTransactionRepository;

    @Mock
    private LoanRepositoryWrapper loanRepositoryWrapper;

    @Mock
    private LoanChargeReadPlatformService loanChargeReadPlatformService;

    @Mock
    private LoanUtilService loanUtilService;

    @Mock
    private ScheduleGeneratorDTO scheduleGeneratorDTO;

    // Additional dependencies required by the constructor
    @Mock
    private AccountTransfersWritePlatformService accountTransfersWritePlatformService;

    @Mock
    private JournalEntryWritePlatformService journalEntryWritePlatformService;

    @Mock
    private LoanWritePlatformService loanWritePlatformService;

    @Mock
    private AccountAssociationsReadPlatformService accountAssociationsReadPlatformService;

    @Mock
    private FromJsonHelper fromApiJsonHelper;

    @Mock
    private ConfigurationDomainService configurationDomainService;

    @Mock
    private LoanRepaymentScheduleTransactionProcessorFactory loanRepaymentScheduleTransactionProcessorFactory;

    @Mock
    private AccountTransferDetailRepository accountTransferDetailRepository;

    @Mock
    private LoanChargeAssembler loanChargeAssembler;

    @Mock
    private LoanDownPaymentTransactionValidator loanDownPaymentTransactionValidator;

    @Mock
    private LoanScheduleService loanScheduleService;

    @Mock
    private ReprocessLoanTransactionsService reprocessLoanTransactionsService;

    @Mock
    private LoanAdjustmentService loanAdjustmentService;

    @Mock
    private LoanAccountingBridgeMapper loanAccountingBridgeMapper;

    @Mock
    private CustomLoanChargeRepository customLoanChargeRepository;

    @Mock
    private LoanArrearsAgingService loanArrearsAgingService;

    // Additional dependencies from parent class
    @Mock
    private LoanAccountDomainService loanAccountDomainService;

    @Mock
    private SavingsAccountWritePlatformService savingsAccountWritePlatformService;

    @Mock
    private PaymentTypeReadPlatformService paymentTypeReadPlatformService;

    @InjectMocks
    private CredXLoanChargeWritePlatformServiceImpl credXLoanChargeWritePlatformService;

    private MockedStatic<MoneyHelper> moneyHelperMock;

    @BeforeEach
    void setUp() {
        // Setup MoneyHelper static configuration
        moneyHelperMock = mockStatic(MoneyHelper.class);
        moneyHelperMock.when(MoneyHelper::getMathContext).thenReturn(new MathContext(12, RoundingMode.HALF_EVEN));
        moneyHelperMock.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);

        // Setup common mocks
        when(loan.getCurrency()).thenReturn(monetaryCurrency);
        when(monetaryCurrency.getCode()).thenReturn(CURRENCY_CODE);
        when(monetaryCurrency.getDigitsAfterDecimal()).thenReturn(2);
        when(monetaryCurrency.getCurrencyInMultiplesOf()).thenReturn(1);

        // Mock the toData() method to return a proper CurrencyData
        CurrencyData currencyData = new CurrencyData(CURRENCY_CODE, 2, 1);
        when(monetaryCurrency.toData()).thenReturn(currencyData);
        when(loan.getId()).thenReturn(LOAN_ID);
        when(loanCharge.getId()).thenReturn(LOAN_CHARGE_ID);
        when(externalId.getValue()).thenReturn(EXTERNAL_ID_VALUE);
        when(loanCharge.getExternalId()).thenReturn(externalId);
        when(loanTransaction.getId()).thenReturn(3L);
        when(loanTransaction.getExternalId()).thenReturn(externalId);

        // Mock loan charge amount methods
        Money amountOutstanding = Money.of(currencyData, new BigDecimal("100.00"));
        Money zeroAmount = Money.of(currencyData, BigDecimal.ZERO);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);
        when(loanCharge.getAmount(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(zeroAmount);
        when(loanCharge.getAmountWaived(any(MonetaryCurrency.class))).thenReturn(zeroAmount);

        // Mock installment charge for installment fee tests
        LoanInstallmentCharge installmentCharge = mock(LoanInstallmentCharge.class);
        when(installmentCharge.waive(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);
        when(loanCharge.getInstallmentLoanCharge(anyInt())).thenReturn(installmentCharge);
        when(loanCharge.getUnpaidInstallmentLoanCharge()).thenReturn(installmentCharge);

        // Mock repayment installment
        LoanRepaymentScheduleInstallment repaymentInstallment = mock(LoanRepaymentScheduleInstallment.class);
        when(repaymentInstallment.getInstallmentNumber()).thenReturn(1);
        when(installmentCharge.getRepaymentInstallment()).thenReturn(repaymentInstallment);

        // Mock schedule generator DTO
        ScheduleGeneratorDTO scheduleGeneratorDTO = mock(ScheduleGeneratorDTO.class);
        when(loanUtilService.buildScheduleGeneratorDTO(any(Loan.class), isNull(LocalDate.class))).thenReturn(scheduleGeneratorDTO);

        // Setup JsonCommand mocks
        when(jsonCommand.bigDecimalValueOfParameterNamed("amount")).thenReturn(ADJUSTMENT_AMOUNT);
        when(jsonCommand.locale()).thenReturn(LOCALE);
        when(jsonCommand.commandId()).thenReturn(1L);
        when(jsonCommand.stringValueOfParameterNamed("note")).thenReturn(NOTE_TEXT);
        when(jsonCommand.json()).thenReturn("{}");

        // Setup external ID factory
        when(externalIdFactory.createFromCommand(any(JsonCommand.class), anyString())).thenReturn(externalId);

        // Setup loan assembler
        when(loanAssembler.assembleFrom(LOAN_ID)).thenReturn(loan);

        // Setup loan charge repository to return our mock loan charge
        when(loanChargeRepository.findById(LOAN_CHARGE_ID)).thenReturn(Optional.of(loanCharge));

        // Setup loan util service
        when(loanUtilService.buildScheduleGeneratorDTO(any(Loan.class), any(LocalDate.class))).thenReturn(scheduleGeneratorDTO);

        // Setup loan charge read platform service
        when(loanChargeReadPlatformService.retrieveLoanChargesPaidBy(anyLong(), any(), any())).thenReturn(Collections.emptyList());

        // Non-down-payment installment so LoanRepaymentScheduleProcessingWrapper#reprocess (invoked by the waive
        // flow when the charge is not paid/partially paid) finds a "first normal period" instead of throwing
        // NoSuchElementException on an empty repayment schedule.
        final Money zeroMoneyForInstallment = Money.zero(monetaryCurrency);
        LoanRepaymentScheduleInstallment repaymentScheduleInstallmentForReprocess = mock(LoanRepaymentScheduleInstallment.class);
        when(repaymentScheduleInstallmentForReprocess.getInstallmentNumber()).thenReturn(1);
        when(repaymentScheduleInstallmentForReprocess.isDownPayment()).thenReturn(false);
        when(repaymentScheduleInstallmentForReprocess.getDueDate()).thenReturn(BUSINESS_DATE);
        when(repaymentScheduleInstallmentForReprocess.isRecalculatedInterestComponent()).thenReturn(false);
        when(repaymentScheduleInstallmentForReprocess.getInterestCharged(any(MonetaryCurrency.class))).thenReturn(zeroMoneyForInstallment);
        when(repaymentScheduleInstallmentForReprocess.getPrincipal(any(MonetaryCurrency.class))).thenReturn(zeroMoneyForInstallment);
        when(repaymentScheduleInstallmentForReprocess.getFeeChargesCharged(any(MonetaryCurrency.class)))
                .thenReturn(zeroMoneyForInstallment);
        when(repaymentScheduleInstallmentForReprocess.getPenaltyChargesCharged(any(MonetaryCurrency.class)))
                .thenReturn(zeroMoneyForInstallment);
        when(repaymentScheduleInstallmentForReprocess.getPenaltyChargesOutstanding(any(MonetaryCurrency.class)))
                .thenReturn(zeroMoneyForInstallment);
        when(repaymentScheduleInstallmentForReprocess.getFeeChargesOutstanding(any(MonetaryCurrency.class)))
                .thenReturn(zeroMoneyForInstallment);
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(repaymentScheduleInstallmentForReprocess));

        // LoanChargeSettlementUtils.closeIfFullySettled (invoked after every waive) needs a non-null summary;
        // default to "not repaid in full" so existing ACTIVE-status assertions in tests keep holding.
        LoanSummary loanSummary = mock(LoanSummary.class);
        when(loanSummary.isRepaidInFull(any(MonetaryCurrency.class))).thenReturn(false);
        when(loan.getSummary()).thenReturn(loanSummary);
    }

    @AfterEach
    void tearDown() {
        if (moneyHelperMock != null) {
            moneyHelperMock.close();
        }
    }

    @Test
    void testAdjustmentForLoanChargeValidatesRequest() {
        // Given
        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            try {
                credXLoanChargeWritePlatformService.adjustmentForLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);
            } catch (Exception e) {
                // Expected to fail due to missing mocks, but we can verify the validation was called
            }

            // Then
            verify(loanChargeApiJsonValidator).validateLoanChargeAdjustmentRequest(LOAN_ID, LOAN_CHARGE_ID, jsonCommand.json());
        }
    }

    @Test
    void testWaiveLoanChargeLoanInactiveThrowsException() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.CLOSED_OBLIGATIONS_MET);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When & Then
            assertThrows(LoanChargeCannotBeWaivedException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        }
    }

    @Test
    void testWaiveLoanChargeAlreadyWaivedThrowsException() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(true);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When & Then
            assertThrows(LoanChargeCannotBeWaivedException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        }
    }

    @Test
    void partiallyPaidOverduePenaltyCannotBeWaived() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money amountOutstanding = Money.of(monetaryCurrency.toData(), new BigDecimal("40.00"));
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            GeneralPlatformDomainRuleException exception = assertThrows(GeneralPlatformDomainRuleException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
            assertEquals("error.msg.loan.charge.partially.paid.lpi.cannot.be.waived", exception.getGlobalisationMessageCode());
        }
        verify(businessEventNotifierService, never()).notifyPreBusinessEvent(any());
    }

    @Test
    void unpaidOverduePenaltyStillPassesThePartialPaidGuard() {
        stubSuccessfulOperatorWaive();
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID,
                    jsonCommand);

            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
        }
        verify(businessEventNotifierService).notifyPreBusinessEvent(any());
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void partiallyPaidNonOverduePenaltyCanStillBeWaived() {
        stubSuccessfulOperatorWaive();
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(false);
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money amountOutstanding = Money.of(monetaryCurrency.toData(), new BigDecimal("40.00"));
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID,
                    jsonCommand);

            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
        }
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void partiallyPaidNonPenaltyOverdueChargeCanStillBeWaived() {
        stubSuccessfulOperatorWaive();
        when(loanCharge.isPenaltyCharge()).thenReturn(false);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money amountOutstanding = Money.of(monetaryCurrency.toData(), new BigDecimal("40.00"));
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID,
                    jsonCommand);

            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
        }
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void subFilsRemainderOnOverduePenaltyIsNotTreatedAsPartiallyPaid() {
        stubSuccessfulOperatorWaive();
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money remainder = Money.of(monetaryCurrency.toData(), new BigDecimal("0.000001"));
        assertFalse(remainder.isGreaterThanZero(), "Money.of scales a sub-fils remainder to the currency decimal places");
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(remainder);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final LoanChargeCannotBeWaivedException exception = assertThrows(LoanChargeCannotBeWaivedException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
            assertFalse(exception.getMessage() != null && exception.getMessage().contains("partially paid"));
        }
        verify(businessEventNotifierService).notifyPreBusinessEvent(any());
    }

    @Test
    void oneFilsRemainderOnOverduePenaltyIsStillRejected() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money remainder = Money.of(monetaryCurrency.toData(), new BigDecimal("0.01"));
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(remainder);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final GeneralPlatformDomainRuleException exception = assertThrows(GeneralPlatformDomainRuleException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
            assertEquals("error.msg.loan.charge.partially.paid.lpi.cannot.be.waived", exception.getGlobalisationMessageCode());
        }
        verify(businessEventNotifierService, never()).notifyPreBusinessEvent(any());
    }

    @Test
    void bulkWaiveRejectsTheSelectionWhenItIncludesAPartiallyPaidLpi() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        final LoanCharge partialLpi = overdueLpiCharge(21L, LocalDate.of(2024, 1, 12));
        final LoanCharge unpaidLpi = overdueLpiCharge(22L, LocalDate.of(2024, 1, 13));
        final Money partialAmountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        when(partialLpi.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(partialAmountPaid);
        when(customLoanChargeRepository.findAllActiveOverdueChargesByLoanId(eq(LOAN_ID), any()))
                .thenReturn(List.of(partialLpi, unpaidLpi));
        when(loanChargeRepository.findById(21L)).thenReturn(Optional.of(partialLpi));
        when(loanChargeRepository.findById(22L)).thenReturn(Optional.of(unpaidLpi));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            GeneralPlatformDomainRuleException exception = assertThrows(GeneralPlatformDomainRuleException.class,
                    () -> credXLoanChargeWritePlatformService.bulkWaiveOverdueLoanCharges(LOAN_ID, jsonCommand));
            assertEquals("error.msg.loan.charge.partially.paid.lpi.cannot.be.waived", exception.getGlobalisationMessageCode());
        }
        verify(loanTransactionRepository, never()).saveAndFlush(any());
        verify(loanChargeRepository, times(1)).findById(21L);
    }

    @Test
    void bulkWaiveByDateRangeSucceedsWhenThePartialLpiIsOutsideTheSelection() {
        stubSuccessfulBulkWaive();
        final LoanCharge unpaidLpi = overdueLpiCharge(22L, LocalDate.of(2024, 1, 13));
        when(jsonCommand.dateValueOfParameterNamed("dueDate")).thenReturn(LocalDate.of(2024, 1, 13));
        when(customLoanChargeRepository.findByLoanIdAndDueDateRange(eq(LOAN_ID), eq(LocalDate.of(2024, 1, 13)),
                eq(LocalDate.of(2024, 1, 13)), any())).thenReturn(List.of(unpaidLpi));
        when(loanChargeRepository.findById(22L)).thenReturn(Optional.of(unpaidLpi));
        when(loan.getLoanCharges()).thenReturn(Set.of(unpaidLpi));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.bulkWaiveOverdueLoanCharges(LOAN_ID, jsonCommand);

            assertEquals(1, result.getChanges().get("chargesWaived"));
        }
        verify(loanChargeRepository, times(1)).findById(22L);
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void bulkWaiveByEmiSucceedsWhenThePartialLpiIsOnAnotherInstallment() {
        stubSuccessfulBulkWaive();
        final LoanCharge partialLpi = overdueLpiCharge(21L, LocalDate.of(2024, 1, 12));
        final LoanCharge unpaidLpi = overdueLpiCharge(22L, LocalDate.of(2024, 1, 13));
        final Money partialAmountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        when(partialLpi.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(partialAmountPaid);
        when(jsonCommand.hasParameter("removeCompleteEmiOverdue")).thenReturn(true);
        when(jsonCommand.booleanPrimitiveValueOfParameterNamed("removeCompleteEmiOverdue")).thenReturn(true);
        when(jsonCommand.hasParameter("selectedEmiNumbers")).thenReturn(true);
        final JsonArray selectedEmis = new JsonArray();
        selectedEmis.add(2);
        when(jsonCommand.arrayOfParameterNamed("selectedEmiNumbers")).thenReturn(selectedEmis);
        when(customLoanChargeRepository.findAllActiveOverdueChargesByLoanId(eq(LOAN_ID), any())).thenReturn(List.of(partialLpi, unpaidLpi));
        when(loanChargeRepository.findById(21L)).thenReturn(Optional.of(partialLpi));
        when(loanChargeRepository.findById(22L)).thenReturn(Optional.of(unpaidLpi));
        final LoanRepaymentScheduleInstallment firstEmi = installment(1, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 12));
        final LoanRepaymentScheduleInstallment secondEmi = installment(2, LocalDate.of(2024, 1, 12), LocalDate.of(2024, 1, 20));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(firstEmi, secondEmi));
        when(loan.getLoanCharges()).thenReturn(Set.of(partialLpi, unpaidLpi));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.bulkWaiveOverdueLoanCharges(LOAN_ID, jsonCommand);

            assertEquals(1, result.getChanges().get("chargesWaived"));
        }
        verify(loanChargeRepository, never()).findById(21L);
        verify(loanChargeRepository, times(1)).findById(22L);
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void bulkWaiveDoesNotRejectASubFilsRemainder() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        final LoanCharge remainderLpi = overdueLpiCharge(21L, LocalDate.of(2024, 1, 12));
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money remainder = Money.of(monetaryCurrency.toData(), new BigDecimal("0.000001"));
        when(remainderLpi.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(remainderLpi.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(remainder);
        when(customLoanChargeRepository.findAllActiveOverdueChargesByLoanId(eq(LOAN_ID), any())).thenReturn(List.of(remainderLpi));
        when(loanChargeRepository.findById(21L)).thenReturn(Optional.of(remainderLpi));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final CommandProcessingResult result = credXLoanChargeWritePlatformService.bulkWaiveOverdueLoanCharges(LOAN_ID, jsonCommand);

            assertEquals(0, result.getChanges().get("chargesWaived"));
        }
        verify(loanTransactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void backdatedSettlementAutoWaiveStillWaivesAPartiallyPaidLpi() {
        final LocalDate settlementDate = LocalDate.of(2024, 1, 10);
        when(loan.getLoanTransactions()).thenReturn(new ArrayList<>());
        when(loan.findExistingTransactionIds()).thenReturn(List.of());
        when(loan.findExistingReversedTransactionIds()).thenReturn(List.of());
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(externalIdFactory.create()).thenReturn(externalId);
        when(loanAccountingBridgeMapper.deriveAccountingBridgeData(any(), any(), any(), anyBoolean(), eq(loan)))
                .thenReturn(mock(AccountingBridgeDataDTO.class));
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenAnswer(invocation -> {
            final LoanTransaction saved = invocation.getArgument(0);
            saved.setId(53535L);
            return saved;
        });

        final LoanCharge partialLpi = overdueLpiCharge(11L, LocalDate.of(2024, 1, 12));
        final Money amountPaid = Money.of(monetaryCurrency.toData(), new BigDecimal("10.00"));
        final Money amountOutstanding = Money.of(monetaryCurrency.toData(), new BigDecimal("191.01"));
        when(partialLpi.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(amountPaid);
        when(partialLpi.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(amountOutstanding);
        when(loan.getLoanCharges()).thenReturn(Set.of(partialLpi));
        when(loanChargeRepository.findById(11L)).thenReturn(Optional.of(partialLpi));
        when(customLoanChargeRepository.findByLoanIdAndDueDateRange(eq(LOAN_ID), eq(settlementDate), eq(BUSINESS_DATE), any()))
                .thenReturn(List.of(partialLpi));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final Map<String, Object> summary = credXLoanChargeWritePlatformService.waiveOverdueChargesAccruedAfterSettlementDate(LOAN_ID,
                    settlementDate);

            assertEquals(1, summary.get("chargesWaived"));
        }
        verify(reprocessLoanTransactionsService).reprocessTransactions(loan);
        verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
    }

    @Test
    void testWaiveLoanChargeAlreadyPaidThrowsException() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(true);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When & Then
            assertThrows(LoanChargeCannotBeWaivedException.class,
                    () -> credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        }
    }

    @Test
    void testWaiveLoanChargeWithInstallmentFeeValidatesInstallmentCharge() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(true);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());

        // Mock installment charge
        LoanInstallmentCharge installmentCharge = mock(LoanInstallmentCharge.class);
        when(installmentCharge.isWaived()).thenReturn(false);
        when(installmentCharge.isPaid()).thenReturn(false);
        when(installmentCharge.getRepaymentInstallment()).thenReturn(mock(LoanRepaymentScheduleInstallment.class));
        when(loanCharge.getUnpaidInstallmentLoanCharge()).thenReturn(installmentCharge);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            try {
                credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);
            } catch (Exception e) {
                // Expected to fail due to missing mocks, but we can verify the installment charge was accessed
            }

            // Then
            verify(loanCharge, times(2)).getInstallmentLoanCharge(1);
        }
    }

    @Test
    void testWaiveLoanChargeSuccess() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(false);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanCharge.getAmount()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getLoan()).thenReturn(loan);
        when(loanCharge.getCharge()).thenReturn(mock(Charge.class));
        when(loanCharge.getDueDate()).thenReturn(BUSINESS_DATE);

        // Mock charge paid by data
        LoanChargePaidByData chargePaidByData = mock(LoanChargePaidByData.class);
        when(chargePaidByData.getTransactionId()).thenReturn(1L);
        when(loanChargeReadPlatformService.retrieveLoanChargesPaidBy(anyLong(), any(), any())).thenReturn(Collections.singletonList(chargePaidByData));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            // Then
            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
            assertEquals(EXTERNAL_ID_VALUE, result.getResourceExternalId().getValue());

            // Verify key interactions
            verify(loanAssembler).assembleFrom(LOAN_ID);
            verify(loanChargeRepository).findById(LOAN_CHARGE_ID);
            verify(loanChargeValidator).validateLoanIsNotClosed(loan, loanCharge);
            verify(loanTransactionRepository).saveAndFlush(any(LoanTransaction.class));
            verify(loanRepositoryWrapper).save(loan);
            verify(businessEventNotifierService, times(2)).notifyPostBusinessEvent(any());
        }
    }

    @Test
    void testWaiveLoanChargeWithInstallmentFeeSuccess() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(true);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanCharge.getAmount()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getLoan()).thenReturn(loan);
        when(loanCharge.getCharge()).thenReturn(mock(Charge.class));
        when(loanCharge.getDueDate()).thenReturn(BUSINESS_DATE);

        // Mock installment charge
        LoanInstallmentCharge installmentCharge = mock(LoanInstallmentCharge.class);
        when(installmentCharge.isWaived()).thenReturn(false);
        when(installmentCharge.isPaid()).thenReturn(false);
        when(installmentCharge.getRepaymentInstallment()).thenReturn(mock(LoanRepaymentScheduleInstallment.class));
        when(loanCharge.getUnpaidInstallmentLoanCharge()).thenReturn(installmentCharge);

        // Mock charge paid by data
        LoanChargePaidByData chargePaidByData = mock(LoanChargePaidByData.class);
        when(chargePaidByData.getTransactionId()).thenReturn(1L);
        when(loanChargeReadPlatformService.retrieveLoanChargesPaidBy(anyLong(), any(), any())).thenReturn(Collections.singletonList(chargePaidByData));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            // Then
            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
            assertEquals(EXTERNAL_ID_VALUE, result.getResourceExternalId().getValue());

            // Verify installment charge was accessed
            verify(loanCharge, times(2)).getInstallmentLoanCharge(1);
            verify(loanChargeApiJsonValidator).validateInstallmentChargeTransaction(jsonCommand.json());
        }
    }

    @Test
    void testWaiveLoanChargeWithAccrualAccountingSuccess() {
        // Given
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(false);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanCharge.getAmount()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getLoan()).thenReturn(loan);
        when(loanCharge.getCharge()).thenReturn(mock(Charge.class));
        when(loanCharge.getDueDate()).thenReturn(BUSINESS_DATE);

        // Mock charge paid by data for accrual
        LoanChargePaidByData chargePaidByData = mock(LoanChargePaidByData.class);
        when(chargePaidByData.getTransactionId()).thenReturn(1L);
        when(loanChargeReadPlatformService.retrieveLoanChargesPaidBy(LOAN_CHARGE_ID, LoanTransactionType.ACCRUAL, null)).thenReturn(Collections.singletonList(chargePaidByData));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            CommandProcessingResult result = credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            // Then
            assertNotNull(result);
            assertEquals(LOAN_CHARGE_ID, result.getResourceId());
            assertEquals(EXTERNAL_ID_VALUE, result.getResourceExternalId().getValue());

            // Verify accrual processing was called
            verify(loanChargeReadPlatformService).retrieveLoanChargesPaidBy(LOAN_CHARGE_ID, LoanTransactionType.ACCRUAL, null);
        }
    }

    /**
     * Reproduces the "Meltdown in advanced accounting...sum of all charges is not equal to the fee/penalty charge
     * for a transaction" bug: when periodic accrual accounting is enabled and a charge (e.g. a daily overdue/LPI
     * penalty charge, as waived by the backdated-settlement auto-waiver) is waived before it has been fully
     * accrued, the accrued amount is less than the amount being waived. The transaction's penaltyChargesPortion
     * (used by accounting) must then equal the "recognized" component only — NOT the full waived amount — and the
     * LoanChargePaidBy record attached to the transaction must match it exactly, otherwise
     * AccountingProcessorHelper#createJournalEntriesForLoanCharges throws the "Meltdown" exception because
     * sum(loanChargesPaid.amount) != transaction.penaltyChargesPortion.
     */
    @Test
    void testWaiveLoanChargePartiallyAccrued_transactionChargePortionMatchesLoanChargePaidByAmount() {
        // Given: a penalty charge with 100.00 outstanding, but only 40.00 of it has actually been accrued so far.
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(false);
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanCharge.getAmount()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getLoan()).thenReturn(loan);
        when(loanCharge.getCharge()).thenReturn(mock(Charge.class));
        when(loanCharge.getDueDate()).thenReturn(BUSINESS_DATE);

        // The full outstanding (100.00) is what gets waived...
        Money fullOutstanding = Money.of(monetaryCurrency.toData(), ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(fullOutstanding);
        when(loanCharge.getAmountWaived(any(MonetaryCurrency.class))).thenReturn(fullOutstanding);

        // ...but only 40.00 of it has been accrued so far (simulating a same-day auto-waive that races ahead of the
        // nightly periodic accrual job).
        LoanChargePaidByData chargePaidByData = mock(LoanChargePaidByData.class);
        when(chargePaidByData.getAmount()).thenReturn(new BigDecimal("40.00"));
        when(loanChargeReadPlatformService.retrieveLoanChargesPaidBy(LOAN_CHARGE_ID, LoanTransactionType.ACCRUAL, null))
                .thenReturn(Collections.singletonList(chargePaidByData));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            // When
            credXLoanChargeWritePlatformService.waiveLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            // Then: capture the real LoanTransaction that was built and would be handed to the accounting bridge.
            ArgumentCaptor<LoanTransaction> transactionCaptor = ArgumentCaptor.forClass(LoanTransaction.class);
            verify(loanTransactionRepository).saveAndFlush(transactionCaptor.capture());
            LoanTransaction waiveTransaction = transactionCaptor.getValue();

            BigDecimal penaltyChargesPortion = waiveTransaction.getPenaltyChargesPortion();
            BigDecimal sumOfLoanChargesPaid = waiveTransaction.getLoanChargesPaid().stream().map(LoanChargePaidBy::getAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            // Only 40.00 was actually recognized as accrued income, so that's what must flow through accounting -
            // NOT the full 100.00 waived amount.
            assertEquals(new BigDecimal("40.00"), penaltyChargesPortion);
            assertEquals(penaltyChargesPortion, sumOfLoanChargesPaid,
                    "sum(loanChargesPaid.amount) must equal transaction.penaltyChargesPortion, or accounting throws "
                            + "'Meltdown in advanced accounting...'");
        }
    }

    /**
     * Regression guard for the midnight LPI (Apply Charge To Overdue Loan Installment) job. Core Fineract replays all
     * repayments after posting overdue penalties; CredX disables that so principal-first / DPD allocations and manual
     * corrections are not reversed.
     */
    @Test
    void shouldNotReprocessTransactionsAfterOverdueChargeApply() throws Exception {
        var method = CredXLoanChargeWritePlatformServiceImpl.class.getDeclaredMethod("shouldReprocessTransactionsAfterOverdueChargeApply",
                Loan.class);
        method.setAccessible(true);

        assertFalse((Boolean) method.invoke(credXLoanChargeWritePlatformService, loan));
    }

    // ----------------------------------------------------------------------------------------------------------------
    // reversePaidLoanCharge - a targeted undo of the paid charge component. It must not reallocate principal/interest
    // or replay unrelated repayments, and the full refunded amount must be credited to linked savings.
    // ----------------------------------------------------------------------------------------------------------------

    private static final BigDecimal REVERSED_PENALTY = new BigDecimal("483.87");

    /** Common wiring for a reversible, already-paid overdue (LPI) penalty charge on loan {@link #LOAN_ID}. */
    private void givenReversablePaidPenalty() {
        final CurrencyData currencyData = new CurrencyData(CURRENCY_CODE, 2, 1);
        // Precompute OUTSIDE when(...) so the mocked-static MoneyHelper interaction does not interleave with stubbing.
        final Money paidAmount = Money.of(currencyData, REVERSED_PENALTY);
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(paidAmount);
        when(loanCharge.isActive()).thenReturn(true);
        when(loanCharge.isPenaltyCharge()).thenReturn(true);
        when(loanCharge.name()).thenReturn("Overdue Interest (LPI)");
        final LoanTransaction originalRepayment = mock(LoanTransaction.class);
        final LoanChargePaidBy originalPaidBy = mock(LoanChargePaidBy.class);
        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        final Set<LoanChargePaidBy> paidBySet = new HashSet<>();
        paidBySet.add(originalPaidBy);
        when(originalPaidBy.getAmount()).thenReturn(REVERSED_PENALTY);
        when(originalPaidBy.getInstallmentNumber()).thenReturn(3);
        when(originalPaidBy.getLoanTransaction()).thenReturn(originalRepayment);
        when(originalRepayment.isNotReversed()).thenReturn(true);
        when(originalRepayment.isReversed()).thenReturn(false);
        when(originalRepayment.getTypeOf()).thenReturn(LoanTransactionType.REPAYMENT);
        when(originalRepayment.getLoanChargesPaid()).thenReturn(Set.of(originalPaidBy));
        when(loanCharge.getLoanChargePaidBySet()).thenReturn(paidBySet);
        when(loanCharge.undoPaidOrPartiallyAmountBy(any(Money.class), eq(3), any(Money.class))).thenReturn(paidAmount);
        when(installment.getInstallmentNumber()).thenReturn(3);
        when(installment.getPenaltyChargesPaid(any(MonetaryCurrency.class))).thenReturn(paidAmount);
        when(installment.unpayPenaltyChargesComponent(eq(BUSINESS_DATE), any(Money.class))).thenReturn(paidAmount);
        when(loan.getLoanTransactions()).thenReturn(List.of(originalRepayment));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(installment));
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loanRepositoryWrapper.findOneWithNotFoundDetection(LOAN_ID)).thenReturn(loan);
        when(externalIdFactory.create()).thenReturn(externalId);

        final PortfolioAccountData linkedSavings = mock(PortfolioAccountData.class);
        when(linkedSavings.getId()).thenReturn(3393L);
        when(linkedSavings.getAccountNo()).thenReturn("000003393");
        when(accountAssociationsReadPlatformService.retriveLoanLinkedAssociation(LOAN_ID)).thenReturn(linkedSavings);
        final CommandProcessingResult depositResult = mock(CommandProcessingResult.class);
        when(depositResult.getResourceId()).thenReturn(999L);
        when(savingsAccountWritePlatformService.deposit(eq(3393L), any(JsonCommand.class))).thenReturn(depositResult);
        when(paymentTypeReadPlatformService.retrieveAllPaymentTypesWithCode()).thenReturn(Collections.emptyList());
        when(fromApiJsonHelper.toJson(any(Map.class)))
                .thenAnswer(invocation -> new com.google.gson.Gson().toJson((Object) invocation.getArgument(0)));
        when(fromApiJsonHelper.parse(anyString()))
                .thenAnswer(invocation -> com.google.gson.JsonParser.parseString(invocation.getArgument(0)));
    }

    @Test
    void reversePaidLoanCharge_onPartiallyPaidLoan_refundsFullAmountWithoutReprocessing() {
        givenReversablePaidPenalty();

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            credXLoanChargeWritePlatformService.reversePaidLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            verify(reprocessLoanTransactionsService, never()).reprocessTransactions(loan);
            final ArgumentCaptor<JsonCommand> depositCommand = ArgumentCaptor.forClass(JsonCommand.class);
            verify(savingsAccountWritePlatformService).deposit(eq(3393L), depositCommand.capture());
            assertTrue(depositCommand.getValue().json().contains("483.87"));
        }
    }

    @Test
    void reversePaidLoanCharge_createsTargetedRefundOnOriginalInstallment() {
        givenReversablePaidPenalty();
        LoanOverdueInstallmentCharge overdueInstallmentCharge = mock(LoanOverdueInstallmentCharge.class);
        LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        when(loanCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(loanCharge.getOverdueInstallmentCharge()).thenReturn(overdueInstallmentCharge);
        when(overdueInstallmentCharge.getInstallment()).thenReturn(installment);
        when(installment.getInstallmentNumber()).thenReturn(3);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            credXLoanChargeWritePlatformService.reversePaidLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            ArgumentCaptor<LoanTransaction> refundCaptor = ArgumentCaptor.forClass(LoanTransaction.class);
            verify(loanTransactionRepository).saveAndFlush(refundCaptor.capture());
            final LoanTransaction refund = refundCaptor.getValue();
            assertTrue(refund.isRefundForActiveLoan());
            assertSame(loan, refund.getLoan());
            assertEquals("P", refund.getChargeRefundChargeType());
            assertEquals(0, refund.getPrincipalPortion(monetaryCurrency).getAmount().compareTo(BigDecimal.ZERO));
            assertEquals(0, refund.getInterestPortion(monetaryCurrency).getAmount().compareTo(BigDecimal.ZERO));
            assertEquals(0, refund.getPenaltyChargesPortion(monetaryCurrency).getAmount().compareTo(REVERSED_PENALTY));
            LoanChargePaidBy paidBy = refund.getLoanChargesPaid().iterator().next();
            assertEquals(3, paidBy.getInstallmentNumber());
            assertEquals(0, paidBy.getAmount().compareTo(REVERSED_PENALTY.negate()));
            InOrder persistenceOrder = inOrder(loanTransactionRepository, loanChargeRepository);
            persistenceOrder.verify(loanTransactionRepository).saveAndFlush(refund);
            persistenceOrder.verify(loanChargeRepository).saveAndFlush(loanCharge);
        }
    }

    @Test
    void reversedOverdueChargeBlocksRegenerationOnlyForItsOriginalInstallmentAndDate() {
        Charge chargeDefinition = mock(Charge.class);
        LoanCharge reversedCharge = mock(LoanCharge.class);
        LoanTransaction adjustment = mock(LoanTransaction.class);
        LoanChargePaidBy adjustmentPaidBy = mock(LoanChargePaidBy.class);
        LocalDate effectiveDate = LocalDate.of(2026, 8, 17);

        when(reversedCharge.isActive()).thenReturn(false);
        when(reversedCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(reversedCharge.getCharge()).thenReturn(chargeDefinition);
        when(reversedCharge.getDueLocalDate()).thenReturn(effectiveDate);
        when(adjustment.isNotReversed()).thenReturn(true);
        when(adjustment.getTypeOf()).thenReturn(LoanTransactionType.CHARGE_ADJUSTMENT);
        when(adjustment.getLoanChargesPaid()).thenReturn(Set.of(adjustmentPaidBy));
        when(adjustmentPaidBy.getLoanCharge()).thenReturn(reversedCharge);
        when(adjustmentPaidBy.getLoanTransaction()).thenReturn(adjustment);
        when(adjustmentPaidBy.getInstallmentNumber()).thenReturn(1);
        when(reversedCharge.getLoanChargePaidBySet()).thenReturn(Set.of(adjustmentPaidBy));
        when(loan.getLoanCharges()).thenReturn(Set.of(reversedCharge));
        when(loan.getLoanTransactions()).thenReturn(List.of(adjustment));

        assertTrue(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 1, effectiveDate));
        assertFalse(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 2, effectiveDate));
        assertFalse(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 1,
                effectiveDate.plusDays(1)));
    }

    @Test
    void legacyReversedOverdueChargeWithoutInstallmentMetadataStillBlocksSameEmiDate() {
        Charge chargeDefinition = mock(Charge.class);
        LoanCharge reversedCharge = mock(LoanCharge.class);
        LoanTransaction adjustment = mock(LoanTransaction.class);
        LoanChargePaidBy adjustmentPaidBy = mock(LoanChargePaidBy.class);
        LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        Money principal = mock(Money.class);
        LocalDate effectiveDate = LocalDate.of(2026, 8, 17);

        when(reversedCharge.isActive()).thenReturn(false);
        when(reversedCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(reversedCharge.getCharge()).thenReturn(chargeDefinition);
        when(reversedCharge.getDueLocalDate()).thenReturn(effectiveDate);
        when(reversedCharge.getAmountPercentageAppliedTo()).thenReturn(new BigDecimal("100000.00"));
        when(adjustment.isNotReversed()).thenReturn(true);
        when(adjustment.getTypeOf()).thenReturn(LoanTransactionType.CHARGE_ADJUSTMENT);
        when(adjustment.getLoanChargesPaid()).thenReturn(Set.of(adjustmentPaidBy));
        when(adjustmentPaidBy.getLoanCharge()).thenReturn(reversedCharge);
        when(adjustmentPaidBy.getLoanTransaction()).thenReturn(adjustment);
        when(adjustmentPaidBy.getInstallmentNumber()).thenReturn(null);
        when(reversedCharge.getLoanChargePaidBySet()).thenReturn(Set.of(adjustmentPaidBy));
        when(installment.getInstallmentNumber()).thenReturn(1);
        when(installment.getDueDate()).thenReturn(effectiveDate);
        when(installment.getPrincipal(monetaryCurrency)).thenReturn(principal);
        when(principal.getAmount()).thenReturn(new BigDecimal("100000.00"));
        when(loan.getLoanCharges()).thenReturn(Set.of(reversedCharge));
        when(loan.getLoanTransactions()).thenReturn(List.of(adjustment));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(installment));
        when(loan.getCurrency()).thenReturn(monetaryCurrency);

        assertTrue(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 1, effectiveDate));
    }

    @Test
    void refundedActiveOverdueChargeBlocksPenaltyJobRegeneration() {
        Charge chargeDefinition = mock(Charge.class);
        LoanCharge refundedCharge = mock(LoanCharge.class);
        LoanTransaction refund = mock(LoanTransaction.class);
        LoanChargePaidBy refundPaidBy = mock(LoanChargePaidBy.class);
        LoanOverdueInstallmentCharge overdueInstallmentCharge = mock(LoanOverdueInstallmentCharge.class);
        LoanRepaymentScheduleInstallment owningInstallment = mock(LoanRepaymentScheduleInstallment.class);
        LocalDate effectiveDate = LocalDate.of(2026, 8, 17);

        when(refundedCharge.isActive()).thenReturn(true);
        when(refundedCharge.isOverdueInstallmentCharge()).thenReturn(true);
        when(refundedCharge.getCharge()).thenReturn(chargeDefinition);
        when(refundedCharge.getDueLocalDate()).thenReturn(effectiveDate);
        when(refundedCharge.getOverdueInstallmentCharge()).thenReturn(overdueInstallmentCharge);
        when(overdueInstallmentCharge.getInstallment()).thenReturn(owningInstallment);
        when(owningInstallment.getInstallmentNumber()).thenReturn(1);
        when(refund.isNotReversed()).thenReturn(true);
        when(refund.isRefundForActiveLoan()).thenReturn(true);
        when(refund.getChargeRefundChargeType()).thenReturn("P");
        when(refund.getLoanChargesPaid()).thenReturn(Set.of(refundPaidBy));
        when(refundPaidBy.getLoanTransaction()).thenReturn(refund);
        when(refundPaidBy.getLoanCharge()).thenReturn(refundedCharge);
        // A multi-EMI repayment may record a different allocation EMI; it must not override the charge's owner.
        when(refundPaidBy.getInstallmentNumber()).thenReturn(2);
        when(refundedCharge.getLoanChargePaidBySet()).thenReturn(Set.of(refundPaidBy));
        when(loan.getLoanCharges()).thenReturn(Set.of(refundedCharge));
        when(loan.getLoanTransactions()).thenReturn(List.of(refund));

        assertTrue(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 1, effectiveDate));
        assertFalse(credXLoanChargeWritePlatformService.shouldSkipReversedOverdueChargeDate(loan, chargeDefinition, 2, effectiveDate));
    }

    @Test
    void reversePaidLoanCharge_refundDoesNotDependOnLoanOverpayment() {
        givenReversablePaidPenalty();
        when(loan.getTotalOverpaid()).thenReturn(BigDecimal.ZERO);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            credXLoanChargeWritePlatformService.reversePaidLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

            verify(reprocessLoanTransactionsService, never()).reprocessTransactions(loan);
            final ArgumentCaptor<JsonCommand> depositCommand = ArgumentCaptor.forClass(JsonCommand.class);
            verify(savingsAccountWritePlatformService).deposit(eq(3393L), depositCommand.capture());
            final String depositJson = depositCommand.getValue().json();
            assertTrue(depositJson.contains("483.87"), "the complete paid LPI must be refunded to linked savings");
        }
    }

    /**
     * LMS-145: a backdated savings-to-loan settlement auto-waives LPI through
     * {@code waiveOverdueChargesAccruedAfterSettlementDate}. Journal posting must include only the new waive
     * transactions, plus a repayment that was reversed and replayed during the waive. Disbursement, accruals, older
     * repayments and already-reversed transactions keep their original journal entries.
     */
    @Test
    void backdatedSettlementLpiWaiveJournalsOnlyNewWaivesAndReversalReplay() {
        final LocalDate settlementDate = LocalDate.of(2024, 1, 10);
        final long disbursementId = 8425L;
        final long accrualId = 9001L;
        final long olderRepaymentId = 9100L;
        final long alreadyReversedId = 8000L;
        final long replayId = 9101L;
        final long firstWaiveId = 53535L;
        final long secondWaiveId = 53536L;

        final LoanTransaction disbursement = historicalTransaction(disbursementId, false);
        final LoanTransaction accrual = historicalTransaction(accrualId, false);
        final LoanTransaction olderRepayment = historicalTransaction(olderRepaymentId, false);
        final LoanTransaction alreadyReversed = historicalTransaction(alreadyReversedId, true);
        final List<LoanTransaction> transactions = new ArrayList<>(List.of(disbursement, accrual, olderRepayment, alreadyReversed));

        when(loan.getLoanTransactions()).thenReturn(transactions);
        when(loan.findExistingTransactionIds()).thenAnswer(invocation -> transactions.stream().map(LoanTransaction::getId)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toList()));
        when(loan.findExistingReversedTransactionIds()).thenAnswer(invocation -> transactions.stream().filter(LoanTransaction::isReversed)
                .map(LoanTransaction::getId).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toList()));
        doAnswer(invocation -> {
            transactions.add(invocation.getArgument(0));
            return null;
        }).when(loan).addLoanTransaction(any(LoanTransaction.class));

        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.getLoanProduct()).thenReturn(mock(LoanProduct.class));
        when(loan.productId()).thenReturn(10L);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getApprovedPrincipal()).thenReturn(new BigDecimal("244564.20"));
        when(loan.getNetDisbursalAmount()).thenReturn(new BigDecimal("244564.20"));
        when(loan.isCashBasedAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isUpfrontAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isChargedOff()).thenReturn(false);
        when(loan.isFraud()).thenReturn(false);
        when(loan.getSummary().getTotalInterestCharged()).thenReturn(BigDecimal.ZERO);
        when(externalIdFactory.create()).thenReturn(externalId);

        final LoanCharge firstLpi = overdueLpiCharge(11L, LocalDate.of(2024, 1, 12));
        final LoanCharge secondLpi = overdueLpiCharge(12L, LocalDate.of(2024, 1, 13));
        when(loan.getLoanCharges()).thenReturn(Set.of(firstLpi, secondLpi));
        when(loanChargeRepository.findById(11L)).thenReturn(Optional.of(firstLpi));
        when(loanChargeRepository.findById(12L)).thenReturn(Optional.of(secondLpi));
        when(customLoanChargeRepository.findByLoanIdAndDueDateRange(eq(LOAN_ID), eq(settlementDate), eq(BUSINESS_DATE), any()))
                .thenReturn(List.of(firstLpi, secondLpi));

        final AtomicInteger nextWaiveId = new AtomicInteger((int) firstWaiveId);
        final boolean[] replayed = { false };
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenAnswer(invocation -> {
            final LoanTransaction saved = invocation.getArgument(0);
            saved.setId((long) nextWaiveId.getAndIncrement());
            if (!replayed[0]) {
                replayed[0] = true;
                when(olderRepayment.isReversed()).thenReturn(true);
                final LoanTransaction replay = historicalTransaction(replayId, false);
                transactions.add(replay);
            }
            return saved;
        });

        final CustomLoanAccountingBridgeMapper accountingBridge = spy(new CustomLoanAccountingBridgeMapper());
        doAnswer(invocation -> {
            final AccountingBridgeLoanTransactionDTO dto = new AccountingBridgeLoanTransactionDTO();
            dto.setId(invocation.getArgument(0, LoanTransaction.class).getId());
            return dto;
        }).when(accountingBridge).mapToLoanTransactionData(any(LoanTransaction.class), anyString());
        ReflectionTestUtils.setField(credXLoanChargeWritePlatformService, "loanAccountingBridgeMapper", accountingBridge);

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);

            final Map<String, Object> summary = credXLoanChargeWritePlatformService.waiveOverdueChargesAccruedAfterSettlementDate(LOAN_ID,
                    settlementDate);

            assertEquals(2, summary.get("chargesWaived"));
            final ArgumentCaptor<AccountingBridgeDataDTO> bridgeData = ArgumentCaptor.forClass(AccountingBridgeDataDTO.class);
            verify(journalEntryWritePlatformService, times(1)).createJournalEntriesForLoan(bridgeData.capture());
            final List<Long> journaledIds = bridgeData.getValue().getNewLoanTransactions().stream()
                    .map(AccountingBridgeLoanTransactionDTO::getId).toList();
            assertEquals(Set.of(olderRepaymentId, replayId, firstWaiveId, secondWaiveId), new HashSet<>(journaledIds));
            assertEquals(4, journaledIds.size(), "each new waive, the reversal and the replay is posted exactly once");
            assertFalse(journaledIds.contains(disbursementId));
            assertFalse(journaledIds.contains(accrualId));
            assertFalse(journaledIds.contains(alreadyReversedId));

            verify(loanAccrualTransactionBusinessEventService).raiseBusinessEventForAccrualTransactions(eq(loan),
                    argThat(ids -> ids.containsAll(List.of(disbursementId, accrualId, olderRepaymentId, alreadyReversedId))
                            && !ids.contains(firstWaiveId) && !ids.contains(replayId)));
        }
    }

    @Test
    void alignPartialBackdateFlushesWhenPreDateLpiIsMissingFromTheSchedule() {
        final LoanCharge before = overdueOutstanding("82.19", LocalDate.of(2026, 8, 1));
        final LoanRepaymentScheduleInstallment emi = penaltyInstallment(Money.zero(monetaryCurrency));
        when(loan.getLoanCharges()).thenReturn(Set.of(before));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(emi));

        credXLoanChargeWritePlatformService.alignSchedulePenaltyForPartialBackdatedRepayment(LOAN_ID, LocalDate.of(2026, 8, 10));

        verify(emi).addToChargePortion(any(), any(), any(), any(), any(), any(),
                argThat(amount -> amount != null && amount.getAmount().compareTo(new BigDecimal("82.19")) == 0), any(), any());
        verify(loan).updateLoanSummaryDerivedFields();
        verify(loanAccountService).saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
    }

    @Test
    void alignPartialBackdateDoesNotFlushWhenScheduleAlreadyMatches() {
        final LoanCharge before = overdueOutstanding("82.19", LocalDate.of(2026, 8, 1));
        final Money alreadyOnSchedule = Money.of(monetaryCurrency, new BigDecimal("82.19"));
        final LoanRepaymentScheduleInstallment emi = penaltyInstallment(alreadyOnSchedule);
        when(loan.getLoanCharges()).thenReturn(Set.of(before));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(emi));

        credXLoanChargeWritePlatformService.alignSchedulePenaltyForPartialBackdatedRepayment(LOAN_ID, LocalDate.of(2026, 8, 10));

        verify(loanAccountService, never()).saveAndFlushLoanWithDataIntegrityViolationChecks(any());
        verify(emi, never()).addToChargePortion(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void alignAndRestoreIgnoreANullSettlementDate() {
        credXLoanChargeWritePlatformService.alignSchedulePenaltyForPartialBackdatedRepayment(LOAN_ID, null);
        credXLoanChargeWritePlatformService.restoreLpiAfterPartialBackdatedRepayment(null, LocalDate.of(2026, 8, 10));

        verify(loanAssembler, never()).assembleFrom(anyLong());
    }

    @Test
    void restoreAfterPartialBackdateSyncsTheScheduleWhenNothingIsRepriced() {
        final Money zero = Money.zero(monetaryCurrency);
        final LoanRepaymentScheduleInstallment emi = penaltyInstallment(zero);
        when(emi.getFeeChargesCharged(any())).thenReturn(zero);
        when(emi.getPenaltyChargesCharged(any())).thenReturn(zero);
        when(emi.getInstallmentNumber()).thenReturn(1);
        when(loan.getLoanCharges()).thenReturn(Set.of());
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(emi));

        credXLoanChargeWritePlatformService.restoreLpiAfterPartialBackdatedRepayment(LOAN_ID, LocalDate.of(2026, 8, 10));

        verify(loanAssembler, times(2)).assembleFrom(LOAN_ID);
        verify(loanAccountService, never()).saveAndFlushLoanWithDataIntegrityViolationChecks(any());
    }

    @Test
    void restoreAfterPartialBackdatePostsAccrualAdjustmentForOverAccruedLpi() {
        final LocalDate valueDate = LocalDate.of(2026, 11, 26);
        final LoanCharge first = accruedLpi("11.47", "0.08219", valueDate, 2);
        final LoanCharge second = accruedLpi("11.47", "0.08219", valueDate.plusDays(1), 2);
        when(loan.getLoanCharges()).thenReturn(Set.of(first, second));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of());
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.findExistingTransactionIds()).thenReturn(List.of());
        when(loan.findExistingReversedTransactionIds()).thenReturn(List.of());
        when(externalIdFactory.create()).thenReturn(externalId);
        when(loanAccountingBridgeMapper.deriveAccountingBridgeData(any(), any(), any(), anyBoolean(), eq(loan)))
                .thenReturn(mock(AccountingBridgeDataDTO.class));
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(valueDate);

            credXLoanChargeWritePlatformService.restoreLpiAfterPartialBackdatedRepayment(LOAN_ID, valueDate);
        }

        final ArgumentCaptor<LoanTransaction> posted = ArgumentCaptor.forClass(LoanTransaction.class);
        verify(loanTransactionRepository).saveAndFlush(posted.capture());
        final LoanTransaction adjustment = posted.getValue();
        assertEquals(LoanTransactionType.ACCRUAL_ADJUSTMENT, adjustment.getTypeOf());
        assertEquals(valueDate, adjustment.getTransactionDate());
        assertEquals(0, new BigDecimal("12.70").compareTo(adjustment.getPenaltyChargesPortion()));
        final BigDecimal paidBySum = adjustment.getLoanChargesPaid().stream().map(LoanChargePaidBy::getAmount).reduce(BigDecimal.ZERO,
                BigDecimal::add);
        assertEquals(0, adjustment.getPenaltyChargesPortion().compareTo(paidBySum));
        assertEquals(2, adjustment.getLoanChargesPaid().size());
        verify(first.getOverdueInstallmentCharge().getInstallment()).updateAccrualPortion(any(), any(),
                argThat(portion -> portion.getAmount().compareTo(new BigDecimal("5.12")) == 0));
        verify(second.getOverdueInstallmentCharge().getInstallment()).updateAccrualPortion(any(), any(),
                argThat(portion -> portion.getAmount().compareTo(new BigDecimal("5.12")) == 0));
        verify(journalEntryWritePlatformService).createJournalEntriesForLoan(any(AccountingBridgeDataDTO.class));
        verify(loanAccrualTransactionBusinessEventService).raiseBusinessEventForAccrualTransactions(eq(loan), eq(List.of()));
    }

    private LoanCharge accruedLpi(final String accruedAmount, final String rate, final LocalDate dueDate, final int installmentNumber) {
        final LoanCharge charge = mock(LoanCharge.class);
        final AtomicReference<BigDecimal> amount = new AtomicReference<>(new BigDecimal(accruedAmount));
        final Money principal = Money.of(monetaryCurrency, new BigDecimal("6230.00"));
        final Money zero = Money.zero(monetaryCurrency);
        final Money accruedPortion = Money.of(monetaryCurrency, new BigDecimal(accruedAmount));
        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        when(installment.getInstallmentNumber()).thenReturn(installmentNumber);
        when(installment.getPenaltyAccrued(any())).thenReturn(accruedPortion);
        when(installment.getInterestAccrued(any())).thenReturn(zero);
        when(installment.getFeeAccrued(any())).thenReturn(zero);
        when(installment.getPrincipalOutstanding(any())).thenReturn(principal);
        when(installment.getInterestOutstanding(any())).thenReturn(zero);
        final LoanOverdueInstallmentCharge link = mock(LoanOverdueInstallmentCharge.class);
        when(link.getInstallment()).thenReturn(installment);
        when(charge.getOverdueInstallmentCharge()).thenReturn(link);
        when(charge.isActive()).thenReturn(true);
        when(charge.isWaived()).thenReturn(false);
        when(charge.isPenaltyCharge()).thenReturn(true);
        when(charge.isOverdueInstallmentCharge()).thenReturn(true);
        when(charge.getChargeCalculation()).thenReturn(ChargeCalculationType.PERCENT_OF_AMOUNT);
        when(charge.getDueLocalDate()).thenReturn(dueDate);
        when(charge.amountOrPercentage()).thenReturn(new BigDecimal(rate));
        when(charge.getAmountPaid(any())).thenReturn(zero);
        when(charge.getAmountWaived(any())).thenReturn(zero);
        when(charge.getAmountOutstanding(any())).thenReturn(zero);
        when(charge.getAmount(any())).thenAnswer(invocation -> Money.of(monetaryCurrency, amount.get()));
        doAnswer(invocation -> {
            amount.set(new BigDecimal("5.12"));
            return null;
        }).when(charge).update(any(), any(), any(), isNull(), any());

        final LoanTransaction accrual = mock(LoanTransaction.class);
        when(accrual.isReversed()).thenReturn(false);
        when(accrual.isAccrual()).thenReturn(true);
        when(accrual.isAccrualAdjustment()).thenReturn(false);
        final LoanChargePaidBy accrued = mock(LoanChargePaidBy.class);
        when(accrued.getLoanTransaction()).thenReturn(accrual);
        when(accrued.getAmount()).thenReturn(new BigDecimal(accruedAmount));
        final Set<LoanChargePaidBy> paidBy = new HashSet<>();
        paidBy.add(accrued);
        when(charge.getLoanChargePaidBySet()).thenReturn(paidBy);
        return charge;
    }

    private LoanCharge overdueOutstanding(final String amount, final LocalDate dueDate) {
        final LoanCharge charge = mock(LoanCharge.class);
        when(charge.isActive()).thenReturn(true);
        when(charge.isOverdueInstallmentCharge()).thenReturn(true);
        when(charge.isWaived()).thenReturn(false);
        when(charge.getDueLocalDate()).thenReturn(dueDate);
        final Money outstanding = Money.of(monetaryCurrency, new BigDecimal(amount));
        when(charge.getAmountOutstanding(any())).thenReturn(outstanding);
        return charge;
    }

    private LoanRepaymentScheduleInstallment penaltyInstallment(final Money penaltyOutstanding) {
        final LoanRepaymentScheduleInstallment emi = mock(LoanRepaymentScheduleInstallment.class);
        when(emi.isDownPayment()).thenReturn(false);
        when(emi.isAdditional()).thenReturn(false);
        when(emi.isRecalculatedInterestComponent()).thenReturn(false);
        when(emi.getDueDate()).thenReturn(LocalDate.of(2026, 7, 31));
        when(emi.getPenaltyChargesOutstanding(any())).thenReturn(penaltyOutstanding);
        return emi;
    }

    private static LoanTransaction historicalTransaction(final Long id, final boolean reversed) {
        final LoanTransaction transaction = mock(LoanTransaction.class);
        when(transaction.getId()).thenReturn(id);
        when(transaction.isReversed()).thenReturn(reversed);
        return transaction;
    }

    private void stubSuccessfulOperatorWaive() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.isPaid()).thenReturn(false);
        when(loanCharge.isInstalmentFee()).thenReturn(false);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.isInterestBearingAndInterestRecalculationEnabled()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.getLoanCharges()).thenReturn(Set.of());
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenReturn(loanTransaction);
        when(loanRepositoryWrapper.save(any(Loan.class))).thenReturn(loan);
        when(loanCharge.getAmount()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getAmountOutstanding()).thenReturn(ADJUSTMENT_AMOUNT);
        when(loanCharge.getLoan()).thenReturn(loan);
        when(loanCharge.getCharge()).thenReturn(mock(Charge.class));
        when(loanCharge.getDueDate()).thenReturn(BUSINESS_DATE);
        when(loanCharge.isDueDateCharge()).thenReturn(true);
        when(loanCharge.getDueLocalDate()).thenReturn(BUSINESS_DATE);
        when(loanAccountingBridgeMapper.deriveAccountingBridgeData(any(), any(), any(), anyBoolean(), eq(loan)))
                .thenReturn(mock(AccountingBridgeDataDTO.class));
    }

    private void stubSuccessfulBulkWaive() {
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(false);
        when(loan.getDisbursementDate()).thenReturn(BUSINESS_DATE);
        when(loan.getOffice()).thenReturn(mock(Office.class));
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getClientId()).thenReturn(1L);
        when(loan.getGroupId()).thenReturn(null);
        when(loan.getLoanCharges()).thenReturn(Set.of());
        when(loan.findExistingTransactionIds()).thenReturn(Collections.emptyList());
        when(loan.findExistingReversedTransactionIds()).thenReturn(Collections.emptyList());
        when(loanTransactionRepository.saveAndFlush(any(LoanTransaction.class))).thenAnswer(invocation -> {
            final LoanTransaction saved = invocation.getArgument(0);
            saved.setId(99L);
            return saved;
        });
        when(loanRepositoryWrapper.saveAndFlush(any(Loan.class))).thenReturn(loan);
        when(externalIdFactory.create()).thenReturn(externalId);
        when(loanAccountingBridgeMapper.deriveAccountingBridgeData(any(), any(), any(), anyBoolean(), eq(loan)))
                .thenReturn(mock(AccountingBridgeDataDTO.class));
    }

    private LoanRepaymentScheduleInstallment installment(final int number, final LocalDate fromDate, final LocalDate dueDate) {
        final LoanRepaymentScheduleInstallment installment = mock(LoanRepaymentScheduleInstallment.class);
        final Money zero = Money.zero(monetaryCurrency);
        when(installment.getInstallmentNumber()).thenReturn(number);
        when(installment.getFromDate()).thenReturn(fromDate);
        when(installment.getDueDate()).thenReturn(dueDate);
        when(installment.isDownPayment()).thenReturn(false);
        when(installment.isRecalculatedInterestComponent()).thenReturn(false);
        when(installment.getFeeChargesCharged(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getPenaltyChargesCharged(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getPenaltyChargesOutstanding(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getFeeChargesOutstanding(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getPrincipal(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getInterestCharged(any(MonetaryCurrency.class))).thenReturn(zero);
        when(installment.getPenaltyChargesPaid(any(MonetaryCurrency.class))).thenReturn(zero);
        return installment;
    }

    @Test
    void unpaidEarlySettlementFeeOnActiveLoanIsInactivatedAndDeleteEventIsRaised() {
        stubEarlySettlementCharge(true, false, false);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.findExistingTransactionIds()).thenReturn(new ArrayList<>());
        when(customLoanChargeRepository.findAccrualTransactionsByChargeIds(any(), any())).thenReturn(List.of());

        final CommandProcessingResult result = credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

        assertEquals(LOAN_CHARGE_ID, result.getResourceId());
        verify(loanCharge).setActive(false);
        verify(loanChargeValidator).validateLoanChargeIsNotWaived(loan, loanCharge);
        verify(businessEventNotifierService).notifyPreBusinessEvent(any(LoanDeleteChargeBusinessEvent.class));
        verify(businessEventNotifierService).notifyPostBusinessEvent(any(LoanDeleteChargeBusinessEvent.class));
        verify(loanRepositoryWrapper).save(loan);
    }

    @Test
    void unpaidEarlySettlementFeeOnPendingLoanIsInactivated() {
        stubEarlySettlementCharge(true, false, false);
        when(loan.getStatus()).thenReturn(LoanStatus.SUBMITTED_AND_PENDING_APPROVAL);
        when(loan.findExistingTransactionIds()).thenReturn(new ArrayList<>());
        when(customLoanChargeRepository.findAccrualTransactionsByChargeIds(any(), any())).thenReturn(List.of());

        credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

        verify(loanCharge).setActive(false);
        verify(businessEventNotifierService).notifyPostBusinessEvent(any(LoanDeleteChargeBusinessEvent.class));
    }

    @Test
    void partiallyPaidEarlySettlementFeeCannotBeDeleted() {
        stubEarlySettlementCharge(true, false, false);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        final Money paid = Money.of(monetaryCurrency, new BigDecimal("1.00"));
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(paid);

        assertThrows(LoanChargeCannotBeDeletedException.class,
                () -> credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        verify(loanCharge, never()).setActive(false);
    }

    @Test
    void otherChargeTypesStillUseTheStandardDeletePath() {
        final Charge processingFee = mock(Charge.class);
        when(processingFee.isActive()).thenReturn(true);
        when(processingFee.isDeleted()).thenReturn(false);
        when(processingFee.isPenalty()).thenReturn(false);
        when(processingFee.isLoanCharge()).thenReturn(true);
        when(processingFee.getName()).thenReturn("Processing Fee");
        when(loanCharge.getCharge()).thenReturn(processingFee);
        when(loanCharge.hasNotLoanIdentifiedBy(LOAN_ID)).thenReturn(false);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);

        assertThrows(LoanChargeCannotBeDeletedException.class,
                () -> credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        verify(loanCharge, never()).setActive(false);
    }

    @Test
    void approvedLoanCannotDeclineTheEarlySettlementFee() {
        stubEarlySettlementCharge(true, false, false);
        when(loan.getStatus()).thenReturn(LoanStatus.APPROVED);

        assertThrows(LoanChargeCannotBeDeletedException.class,
                () -> credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand));
        verify(loanCharge, never()).setActive(false);
    }

    @Test
    void addingAnEarlySettlementFeeSkipsRepaymentReprocess() {
        stubEarlySettlementCharge(true, false, false);

        final Boolean skipped = ReflectionTestUtils.invokeMethod(credXLoanChargeWritePlatformService,
                "skipRepaymentReprocessForAddedCharge", loanCharge);

        assertEquals(Boolean.TRUE, skipped);
    }

    @Test
    void backdatedEarlySettlementFeeIsRejected() {
        final Charge earlySettlement = earlySettlementDefinition();
        when(jsonCommand.localDateValueOfParameterNamed("dueDate")).thenReturn(BUSINESS_DATE.minusDays(1));

        try (MockedStatic<DateUtils> mockedDateUtils = mockStatic(DateUtils.class)) {
            mockedDateUtils.when(DateUtils::getBusinessLocalDate).thenReturn(BUSINESS_DATE);
            mockedDateUtils.when(() -> DateUtils.isBefore(BUSINESS_DATE.minusDays(1), BUSINESS_DATE)).thenReturn(true);

            assertThrows(GeneralPlatformDomainRuleException.class, () -> ReflectionTestUtils
                    .invokeMethod(credXLoanChargeWritePlatformService, "validateAddedLoanCharge", loan, earlySettlement, jsonCommand));
        }
    }

    @Test
    void dueEarlySettlementFeeDeleteReversesLinkedAccrual() {
        stubEarlySettlementCharge(true, false, false);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.findExistingTransactionIds()).thenReturn(new ArrayList<>(List.of(77L)));
        final LoanTransaction accrual = mock(LoanTransaction.class);
        when(accrual.getId()).thenReturn(77L);
        when(accrual.isReversed()).thenReturn(false);
        when(accrual.getLoanChargesPaid()).thenReturn(Set.of());
        when(customLoanChargeRepository.findAccrualTransactionsByChargeIds(any(), any())).thenReturn(List.of(accrual));

        credXLoanChargeWritePlatformService.deleteLoanCharge(LOAN_ID, LOAN_CHARGE_ID, jsonCommand);

        verify(loanCharge).setActive(false);
        verify(customLoanChargeRepository).findAccrualTransactionsByChargeIds(eq(List.of(LOAN_CHARGE_ID)), eq(LoanTransactionType.ACCRUAL));
    }

    @Test
    void syncOutstandingOverduePenaltyOntoSchedulePreservesSpecifiedDueDateFee() {
        final LocalDate installmentFrom = BUSINESS_DATE.minusMonths(1);
        final LocalDate installmentDue = BUSINESS_DATE;
        final Money feeAmount = Money.of(monetaryCurrency, new BigDecimal("1000.00"));
        final Money zero = Money.zero(monetaryCurrency);

        final LoanRepaymentScheduleInstallment installment = new LoanRepaymentScheduleInstallment(loan, 1, installmentFrom, installmentDue,
                BigDecimal.TEN, BigDecimal.ZERO, new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO, false, null);

        final LoanCharge specifiedDueDateFee = mock(LoanCharge.class);
        when(specifiedDueDateFee.isActive()).thenReturn(true);
        when(specifiedDueDateFee.isOverdueInstallmentCharge()).thenReturn(false);
        when(specifiedDueDateFee.isInstalmentFee()).thenReturn(false);
        when(specifiedDueDateFee.isDueAtDisbursement()).thenReturn(false);
        when(specifiedDueDateFee.isTrancheDisbursementCharge()).thenReturn(false);
        when(specifiedDueDateFee.isPenaltyCharge()).thenReturn(false);
        when(specifiedDueDateFee.getDueLocalDate()).thenReturn(installmentDue);
        when(specifiedDueDateFee.isDueInPeriod(installmentFrom, installmentDue, true)).thenReturn(true);
        when(specifiedDueDateFee.getAmount(monetaryCurrency)).thenReturn(feeAmount);
        when(specifiedDueDateFee.getAmountWaived(monetaryCurrency)).thenReturn(zero);
        when(specifiedDueDateFee.getAmountWrittenOff(monetaryCurrency)).thenReturn(zero);

        when(loan.getCurrency()).thenReturn(monetaryCurrency);
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of(installment));
        when(loan.getLoanCharges()).thenReturn(Set.of(specifiedDueDateFee));

        final boolean mismatch = Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(credXLoanChargeWritePlatformService, "hasRepaymentScheduleChargeMismatch", loan));
        assertFalse(mismatch, "Specified-due-date fee already on the schedule must not trigger a mismatch");

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(credXLoanChargeWritePlatformService,
                "recalculateInstallmentChargesFromActiveLoanCharges", loan);
        assertEquals(0, new BigDecimal("1000.00").compareTo(installment.getFeeChargesCharged(monetaryCurrency).getAmount()),
                "Specified-due-date fee must be preserved on the installment during schedule charge recalculation");
    }

    private void stubEarlySettlementCharge(final boolean active, final boolean waived, final boolean paid) {
        final Charge earlySettlement = earlySettlementDefinition();
        when(loanCharge.getCharge()).thenReturn(earlySettlement);
        when(loanCharge.isActive()).thenReturn(active);
        when(loanCharge.isWaived()).thenReturn(waived);
        when(loanCharge.isPaid()).thenReturn(paid);
        when(loanCharge.hasNotLoanIdentifiedBy(LOAN_ID)).thenReturn(false);
        when(loanCharge.getDueLocalDate()).thenReturn(BUSINESS_DATE);
        when(loanCharge.hasTax()).thenReturn(false);
        when(loan.getCurrency()).thenReturn(monetaryCurrency);
        final Money zero = Money.zero(monetaryCurrency);
        when(loanCharge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(zero);
        when(loanCharge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(zero);
    }

    private Charge earlySettlementDefinition() {
        final Charge charge = mock(Charge.class);
        when(charge.getId()).thenReturn(42L);
        when(charge.getName()).thenReturn("Early Settlement Fee");
        when(charge.isActive()).thenReturn(true);
        when(charge.isDeleted()).thenReturn(false);
        when(charge.isPenalty()).thenReturn(false);
        when(charge.isLoanCharge()).thenReturn(true);
        return charge;
    }

    private LoanCharge overdueLpiCharge(final Long chargeId, final LocalDate dueDate) {
        final LoanCharge charge = mock(LoanCharge.class);
        final Money outstanding = Money.of(monetaryCurrency.toData(), new BigDecimal("201.01"));
        final Money zero = Money.zero(monetaryCurrency);
        when(charge.getId()).thenReturn(chargeId);
        when(charge.isActive()).thenReturn(true);
        when(charge.isWaived()).thenReturn(false);
        when(charge.isPaid()).thenReturn(false);
        when(charge.isInstalmentFee()).thenReturn(false);
        when(charge.isPenaltyCharge()).thenReturn(true);
        when(charge.isOverdueInstallmentCharge()).thenReturn(true);
        when(charge.isDueDateCharge()).thenReturn(true);
        when(charge.getDueLocalDate()).thenReturn(dueDate);
        when(charge.getAmountOutstanding(any(MonetaryCurrency.class))).thenReturn(outstanding);
        when(charge.getAmount(any(MonetaryCurrency.class))).thenReturn(outstanding);
        when(charge.getAmountPaid(any(MonetaryCurrency.class))).thenReturn(zero);
        when(charge.getAmountWaived(any(MonetaryCurrency.class))).thenReturn(zero);
        when(charge.getAmountWrittenOff(any(MonetaryCurrency.class))).thenReturn(zero);
        return charge;
    }

}
