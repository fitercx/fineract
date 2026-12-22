package com.crediblex.fineract.portfolio.account.service;

import static org.apache.fineract.portfolio.account.AccountDetailConstants.fromAccountIdParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.fromAccountTypeParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.toAccountIdParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.toAccountTypeParamName;
import static org.apache.fineract.portfolio.account.api.AccountTransfersApiConstants.transferAmountParamName;
import static org.apache.fineract.portfolio.account.api.AccountTransfersApiConstants.transferDateParamName;

import com.crediblex.fineract.infrastructure.events.business.domain.accounttransfer.SavingsToLoanAccountTransferBusinessEvent;
import com.crediblex.fineract.portfolio.loanaccount.data.CustomAccountTransferDTO;
import com.crediblex.fineract.portfolio.loanaccount.service.CredXLoanChargeWritePlatformService;
import com.crediblex.fineract.portfolio.loanaccount.util.BackdatedRepaymentValidator;
import com.crediblex.fineract.portfolio.loanaccount.util.BackdatedSettlementLpiPolicy;
import com.crediblex.fineract.portfolio.loanaccount.util.CrossEmiOverdueRepayment;
import com.crediblex.fineract.portfolio.loanaccount.util.EarlyFullSettlementAsForeclosure;
import com.crediblex.fineract.portfolio.loanaccount.util.ForeclosureTransactionBreakdown;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.crediblex.fineract.portfolio.loanaccount.util.InstallmentPenaltySyncUtils;
import com.crediblex.fineract.portfolio.loanaccount.util.LocDueDateRepaymentUtils;
import com.crediblex.fineract.portfolio.loanaccount.util.PartialBackdatedLpiReplay;
import com.crediblex.fineract.portfolio.loanaccount.util.SavingsToSavingsTransferContext;
import com.crediblex.fineract.portfolio.savings.service.CredXSavingsAssociatedLoanService;
import com.crediblex.fineract.portfolio.savings.service.CredXSavingsTransactionSubTypeService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.account.PortfolioAccountType;
import org.apache.fineract.portfolio.account.data.AccountTransferDTO;
import org.apache.fineract.portfolio.account.data.AccountTransfersDataValidator;
import org.apache.fineract.portfolio.account.domain.AccountTransferAssembler;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetailRepository;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetails;
import org.apache.fineract.portfolio.account.domain.AccountTransferRepository;
import org.apache.fineract.portfolio.account.domain.AccountTransferTransaction;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.account.exception.DifferentCurrenciesException;
import org.apache.fineract.portfolio.account.service.AccountTransfersWritePlatformServiceImpl;
import org.apache.fineract.portfolio.loanaccount.data.HolidayDetailDTO;
import org.apache.fineract.portfolio.loanaccount.data.ScheduleGeneratorDTO;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountDomainService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSubStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.data.LoanTransactionData;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanDownPaymentHandlerService;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.service.LoanUtilService;
import org.apache.fineract.portfolio.loanaccount.service.LoanWritePlatformService;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.savings.SavingsTransactionBooleanValues;
import org.apache.fineract.portfolio.savings.domain.GSIMRepositoy;
import org.apache.fineract.portfolio.savings.domain.GroupSavingsIndividualMonitoring;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Primary
@Service
@Slf4j
public class CustomAccountTransfersWritePlatformServiceImpl extends AccountTransfersWritePlatformServiceImpl {

    private final LoanDownPaymentHandlerService loanDownPaymentHandlerService;
    private final LoanUtilService loanUtilService;
    private final LoanLifecycleStateMachine defaultLoanLifecycleStateMachine;
    protected final BusinessEventNotifierService businessEventNotifierService;
    private final CredXSavingsTransactionSubTypeService transactionSubTypeService;
    private final CredXSavingsAssociatedLoanService associatedLoanService;
    private final CredXLoanChargeWritePlatformService credXLoanChargeWritePlatformService;
    @Autowired
    @Lazy
    private LoanWritePlatformService loanWritePlatformService;

    public CustomAccountTransfersWritePlatformServiceImpl(AccountTransfersDataValidator accountTransfersDataValidator,
            AccountTransferAssembler accountTransferAssembler, AccountTransferRepository accountTransferRepository,
            SavingsAccountAssembler savingsAccountAssembler, SavingsAccountDomainService savingsAccountDomainService,
            LoanAssembler loanAccountAssembler, LoanAccountDomainService loanAccountDomainService,
            SavingsAccountWritePlatformService savingsAccountWritePlatformService,
            AccountTransferDetailRepository accountTransferDetailRepository, LoanReadPlatformService loanReadPlatformService,
            GSIMRepositoy gsimRepository, ConfigurationDomainService configurationDomainService, ExternalIdFactory externalIdFactory,
            FineractProperties fineractProperties, LoanDownPaymentHandlerService loanDownPaymentHandlerService,
            LoanUtilService loanUtilService, LoanLifecycleStateMachine defaultLoanLifecycleStateMachine,
            BusinessEventNotifierService businessEventNotifierService, CredXSavingsTransactionSubTypeService transactionSubTypeService,
            CredXSavingsAssociatedLoanService associatedLoanService,
            @Lazy CredXLoanChargeWritePlatformService credXLoanChargeWritePlatformService) {
        super(accountTransfersDataValidator, accountTransferAssembler, accountTransferRepository, savingsAccountAssembler,
                savingsAccountDomainService, loanAccountAssembler, loanAccountDomainService, savingsAccountWritePlatformService,
                accountTransferDetailRepository, loanReadPlatformService, gsimRepository, configurationDomainService, externalIdFactory,
                fineractProperties);
        this.loanDownPaymentHandlerService = loanDownPaymentHandlerService;
        this.loanUtilService = loanUtilService;
        this.defaultLoanLifecycleStateMachine = defaultLoanLifecycleStateMachine;
        this.businessEventNotifierService = businessEventNotifierService;
        this.transactionSubTypeService = transactionSubTypeService;
        this.associatedLoanService = associatedLoanService;
        this.credXLoanChargeWritePlatformService = credXLoanChargeWritePlatformService;
    }

    /**
     * When a savings -> loan settlement is BACKDATED (transaction date earlier than the current business date), the
     * daily LPI charges accrued for the in-between days (e.g. money received Friday, settlement recorded Monday) should
     * not stick to the loan. Waive those post-settlement-date LPI charges through the standard waiver (journal entries
     * + audit trail); repayment schedule dates are never touched. Returns a summary for surfacing to the operator, or
     * null when nothing was waived.
     */
    /**
     * Applies the exact same backdated-repayment guard as the direct-repayment path
     * ({@code CustomLoanWritePlatformServiceJpaRepositoryImpl#makeLoanRepaymentWithChargeRefundChargeType}) before a
     * savings-to-loan "Transfer funds" settlement is allowed to post as a backdated (value date in the past) repayment.
     * Previously this path did not call this check at all, silently accepting backdated transfers onto
     * interest-recalculation-enabled loans that would be rejected outright as a direct repayment - see BUG_REPORT.md
     * Finding #1. The same call also rejects a value date earlier than the latest non-accrual transaction on the loan.
     * Accrual transactions do not count. The interest-recalculation part is a no-op for every real production loan
     * product, which does not have interest recalculation enabled.
     */
    private void validateBackdatedTransferAllowed(final Loan loan, final LocalDate transactionDate) {
        final LocalDate businessDate = DateUtils.getBusinessLocalDate();
        if (transactionDate != null && transactionDate.isBefore(businessDate)) {
            BackdatedRepaymentValidator.validateBackdatedRepaymentAllowed(loan, transactionDate);
        }
    }

    /**
     * LMS-136: Transfer from Savings that would fully settle the loan before the last installment due date follows
     * foreclosure. Foreclosure withdraws the foreclosure quote from linked savings, so this intercept runs before the
     * regular repayment withdrawal.
     */
    private CommandProcessingResult forecloseIfEarlyFullSettlementTransfer(final JsonCommand command, final Loan loan, final Long loanId,
            final LocalDate transactionDate, final BigDecimal transactionAmount) {
        if (this.loanWritePlatformService == null
                || !EarlyFullSettlementAsForeclosure.isBeforeContractualCloseDate(loan, transactionDate)) {
            return null;
        }
        final LoanTransactionData quote;
        try {
            quote = this.loanReadPlatformService.retrieveLoanForeclosureTemplate(loanId, transactionDate);
        } catch (final RuntimeException ex) {
            log.info("Early full settlement transfer stays a repayment for loan {} on {}: {}", loanId, transactionDate, ex.getMessage());
            return null;
        }
        if (quote == null || quote.getAmount() == null) {
            return null;
        }
        if (!EarlyFullSettlementAsForeclosure.amountAttemptsEarlyFullSettlement(loan, transactionAmount, quote.getAmount())) {
            return null;
        }
        if (!EarlyFullSettlementAsForeclosure.amountCoversForeclosureQuote(transactionAmount, quote.getAmount())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.early.full.settlement.requires.foreclosure.amount",
                    "Paying off this loan before the last installment due date is an early settlement. The foreclosure amount is "
                            + quote.getAmount() + ". Partial payments and the current EMI keep contractual interest.",
                    quote.getAmount(), transactionAmount);
        }
        final JsonObject json = new JsonObject();
        json.addProperty("dateFormat", command.dateFormat());
        json.addProperty("locale", command.locale());
        json.addProperty("transactionDate", command.stringValueOfParameterNamed(transferDateParamName));
        if (command.hasParameter("transferDescription")) {
            json.addProperty("note", command.stringValueOfParameterNamed("transferDescription"));
        }
        json.addProperty("isForcedClosure", false);
        json.addProperty("isRestructured", false);
        final String payload = json.toString();
        final JsonCommand foreclosureCommand = JsonCommand.fromExistingCommand(command, JsonParser.parseString(payload),
                command.getClientId());
        log.info("Routing early full settlement transfer on loan {} as of {} to foreclosure for {}", loanId, transactionDate,
                quote.getAmount());
        return this.loanWritePlatformService.forecloseLoan(loanId, foreclosureCommand);
    }

    private static boolean keepsLaterLpi(final Loan loan, final LocalDate settlementDate, final BigDecimal transactionAmount) {
        return BackdatedSettlementLpiPolicy.keepsLaterLpi(loan, settlementDate, transactionAmount,
                LocDueDateRepaymentUtils.isOnInstallmentDueDate(loan, settlementDate));
    }

    private Map<String, Object> waiveBackdatedSettlementLpi(final Long loanId, final LocalDate settlementDate) {
        final Map<String, Object> summary = this.credXLoanChargeWritePlatformService.waiveOverdueChargesAccruedAfterSettlementDate(loanId,
                settlementDate);
        final Object waived = summary != null ? summary.get("chargesWaived") : null;
        if (waived instanceof Number number && number.intValue() > 0) {
            log.info("Backdated settlement on loan {} (date {}) auto-waived {} LPI charge(s): {}", loanId, settlementDate, number, summary);
            return summary;
        }
        return null;
    }

    @Override
    public CommandProcessingResult create(JsonCommand command) {
        boolean isRegularTransaction = true;

        this.accountTransfersDataValidator.validate(command);

        final LocalDate transactionDate = command.localDateValueOfParameterNamed(transferDateParamName);
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed(transferAmountParamName);

        final Locale locale = command.extractLocale();
        final DateTimeFormatter fmt = DateTimeFormatter.ofPattern(command.dateFormat()).withLocale(locale);

        final Integer fromAccountTypeId = command.integerValueSansLocaleOfParameterNamed(fromAccountTypeParamName);
        final PortfolioAccountType fromAccountType = PortfolioAccountType.fromInt(fromAccountTypeId);

        final Integer toAccountTypeId = command.integerValueSansLocaleOfParameterNamed(toAccountTypeParamName);
        final PortfolioAccountType toAccountType = PortfolioAccountType.fromInt(toAccountTypeId);

        final PaymentDetail paymentDetail = null;
        Long fromSavingsAccountId = null;
        Long transferDetailId = null;
        boolean isInterestTransfer = false;
        boolean isAccountTransfer = true;
        Long fromLoanAccountId = null;
        boolean isWithdrawBalance = false;
        Map<String, Object> backdatedLpiWaiveSummary = null;
        final boolean backdatedTxnsAllowedTill = false;

        if (isSavingsToSavingsAccountTransfer(fromAccountType, toAccountType)) {

            fromSavingsAccountId = command.longValueOfParameterNamed(fromAccountIdParamName);
            final SavingsAccount fromSavingsAccount = this.savingsAccountAssembler.assembleFrom(fromSavingsAccountId,
                    backdatedTxnsAllowedTill);

            final SavingsTransactionBooleanValues transactionBooleanValues = new SavingsTransactionBooleanValues(isAccountTransfer,
                    isRegularTransaction, fromSavingsAccount.isWithdrawalFeeApplicableForTransfer(), isInterestTransfer, isWithdrawBalance);
            final SavingsAccountTransaction withdrawal = SavingsToSavingsTransferContext
                    .run(() -> this.savingsAccountDomainService.handleWithdrawal(fromSavingsAccount, fmt, transactionDate,
                            transactionAmount, paymentDetail, transactionBooleanValues, backdatedTxnsAllowedTill));

            final Long toSavingsId = command.longValueOfParameterNamed(toAccountIdParamName);
            final SavingsAccount toSavingsAccount = this.savingsAccountAssembler.assembleFrom(toSavingsId, backdatedTxnsAllowedTill);

            final SavingsAccountTransaction deposit = SavingsToSavingsTransferContext
                    .run(() -> this.savingsAccountDomainService.handleDeposit(toSavingsAccount, fmt, transactionDate, transactionAmount,
                            paymentDetail, isAccountTransfer, isRegularTransaction, backdatedTxnsAllowedTill));

            if (!fromSavingsAccount.getCurrency().getCode().equals(toSavingsAccount.getCurrency().getCode())) {
                throw new DifferentCurrenciesException(fromSavingsAccount.getCurrency().getCode(),
                        toSavingsAccount.getCurrency().getCode());
            }

            if (isSameClient(fromSavingsAccount, toSavingsAccount)) {
                this.transactionSubTypeService.markInternalTransferWithdrawal(withdrawal.getId());
                this.transactionSubTypeService.markInternalTransferDeposit(deposit.getId());
            }

            final AccountTransferDetails accountTransferDetails = this.accountTransferAssembler.assembleSavingsToSavingsTransfer(command,
                    fromSavingsAccount, toSavingsAccount, withdrawal, deposit);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferDetailId = accountTransferDetails.getId();

        } else if (isSavingsToLoanAccountTransfer(fromAccountType, toAccountType)) {
            //
            fromSavingsAccountId = command.longValueOfParameterNamed(fromAccountIdParamName);
            final SavingsAccount fromSavingsAccount = this.savingsAccountAssembler.assembleFrom(fromSavingsAccountId,
                    backdatedTxnsAllowedTill);

            final Long toLoanAccountId = command.longValueOfParameterNamed(toAccountIdParamName);
            Loan toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccountId);
            final CommandProcessingResult earlyForeclosure = forecloseIfEarlyFullSettlementTransfer(command, toLoanAccount,
                    toLoanAccountId, transactionDate, transactionAmount);
            if (earlyForeclosure != null) {
                return earlyForeclosure;
            }

            final SavingsTransactionBooleanValues transactionBooleanValues = new SavingsTransactionBooleanValues(isAccountTransfer,
                    isRegularTransaction, fromSavingsAccount.isWithdrawalFeeApplicableForTransfer(), isInterestTransfer, isWithdrawBalance);
            final SavingsAccountTransaction withdrawal = this.savingsAccountDomainService.handleWithdrawal(fromSavingsAccount, fmt,
                    transactionDate, transactionAmount, paymentDetail, transactionBooleanValues, backdatedTxnsAllowedTill);
            this.transactionSubTypeService.markEmiTransfer(withdrawal.getId());

            final Boolean isHolidayValidationDone = false;
            final HolidayDetailDTO holidayDetailDto = null;
            final boolean isRecoveryRepayment = false;
            final String chargeRefundChargeType = null;

            validateBackdatedTransferAllowed(toLoanAccount, transactionDate);
            CrossEmiOverdueRepayment.validateRepayment(toLoanAccount, transactionDate, transactionAmount);

            // Partial settlement (backdated, or on the installment due date) leaves the loan active: collect LPI
            // strictly before the value date and keep later rows outstanding. A full close still waives.
            final boolean keepLaterLpi = keepsLaterLpi(toLoanAccount, transactionDate, transactionAmount);
            if (keepLaterLpi) {
                this.credXLoanChargeWritePlatformService.waivePostValueDateLpiOnInstallmentsClearedByPartial(toLoanAccountId,
                        transactionDate, transactionAmount);
                this.credXLoanChargeWritePlatformService.alignSchedulePenaltyForPartialBackdatedRepayment(toLoanAccountId, transactionDate);
                toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccountId);
            } else {
                // Backdated settlement: waive post-value-date LPI BEFORE the repayment posts. Waiving first ensures:
                // (1) the allocation cannot consume those charges as "paid" before the waive can touch them, and
                // (2) with waive transactions capped at the settlement value date (see
                // CredXLoanChargeWritePlatformServiceImpl),
                // isChronologicallyLatestRepaymentOrWaiver returns true for the repayment, so processLatestTransaction
                // runs (not reprocessTransactions) and the kept LPI charges remain visible to allocation.
                backdatedLpiWaiveSummary = waiveBackdatedSettlementLpi(toLoanAccountId, transactionDate);
                if (backdatedLpiWaiveSummary != null) {
                    // waiveBackdatedSettlementLpi assembles its own Loan instance and flushes to DB; reload so that
                    // the persisted waive transactions and updated penalty state are visible to makeRepayment below.
                    toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccountId);
                }
                // Map every remaining (pre-value-date) LPI charge onto the schedule. Without this, a repayment only
                // pays the single day already sitting on the installment and leaves the other overdue days outstanding.
                this.credXLoanChargeWritePlatformService.syncOutstandingOverduePenaltyOntoSchedule(toLoanAccountId);
                toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccountId);
            }

            ExternalId externalId = externalIdFactory.create();
            final Loan toLoanForRepayment = toLoanAccount;
            final LoanTransaction loanRepaymentTransaction = PartialBackdatedLpiReplay.aligningFrom(keepLaterLpi ? transactionDate : null,
                    () -> this.loanAccountDomainService.makeRepayment(LoanTransactionType.REPAYMENT, toLoanForRepayment, transactionDate,
                            transactionAmount, paymentDetail, null, externalId, isRecoveryRepayment, chargeRefundChargeType,
                            isAccountTransfer, holidayDetailDto, isHolidayValidationDone));
            toLoanAccount = loanRepaymentTransaction.getLoan();
            if (keepLaterLpi) {
                this.credXLoanChargeWritePlatformService.restoreLpiAfterPartialBackdatedRepayment(toLoanAccountId, transactionDate);
            }
            final AccountTransferDetails accountTransferDetails = this.accountTransferAssembler.assembleSavingsToLoanTransfer(command,
                    fromSavingsAccount, toLoanAccount, withdrawal, loanRepaymentTransaction);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferDetailId = accountTransferDetails.getId();
            this.associatedLoanService.recordEmiTransfer(withdrawal.getId(), toLoanAccount.getId(), loanRepaymentTransaction.getId());

            this.businessEventNotifierService
                    .notifyPostBusinessEvent(new SavingsToLoanAccountTransferBusinessEvent(accountTransferDetails));

        } else if (isLoanToSavingsAccountTransfer(fromAccountType, toAccountType)) {
            // FIXME - kw - ADD overpaid loan to savings account transfer
            // support.

            fromLoanAccountId = command.longValueOfParameterNamed(fromAccountIdParamName);
            final Loan fromLoanAccount = this.loanAccountAssembler.assembleFrom(fromLoanAccountId);
            ExternalId externalId = externalIdFactory.create();
            final LoanTransaction loanRefundTransaction = this.loanAccountDomainService.makeRefund(fromLoanAccountId,
                    new CommandProcessingResultBuilder(), transactionDate, transactionAmount, paymentDetail, null, externalId);

            final Long toSavingsAccountId = command.longValueOfParameterNamed(toAccountIdParamName);
            final SavingsAccount toSavingsAccount = this.savingsAccountAssembler.assembleFrom(toSavingsAccountId, backdatedTxnsAllowedTill);

            final SavingsAccountTransaction deposit = this.savingsAccountDomainService.handleDeposit(toSavingsAccount, fmt, transactionDate,
                    transactionAmount, paymentDetail, isAccountTransfer, isRegularTransaction, backdatedTxnsAllowedTill);
            this.associatedLoanService.recordLoanLink(deposit.getId(), fromLoanAccount.getId());

            final AccountTransferDetails accountTransferDetails = this.accountTransferAssembler.assembleLoanToSavingsTransfer(command,
                    fromLoanAccount, toSavingsAccount, deposit, loanRefundTransaction);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferDetailId = accountTransferDetails.getId();

        }

        final CommandProcessingResultBuilder builder = new CommandProcessingResultBuilder().withEntityId(transferDetailId);

        if (fromAccountType.isSavingsAccount()) {
            builder.withSavingsId(fromSavingsAccountId);
        }
        if (fromAccountType.isLoanAccount()) {
            builder.withLoanId(fromLoanAccountId);
        }
        if (backdatedLpiWaiveSummary != null) {
            // Surfaced to the UI so the operator sees how much late-payment interest was auto-waived for the
            // backdated days.
            builder.with(backdatedLpiWaiveSummary);
        }

        return builder.build();
    }

    @Override
    @Transactional
    public Long transferFunds(final AccountTransferDTO accountTransferDTO) {
        Long transferTransactionId = null;
        final boolean isAccountTransfer = true;
        final boolean isRegularTransaction = accountTransferDTO.isRegularTransaction();
        final boolean backdatedTxnsAllowedTill = false;
        AccountTransferDetails accountTransferDetails = accountTransferDTO.getAccountTransferDetails();
        if (isSavingsToLoanAccountTransfer(accountTransferDTO.getFromAccountType(), accountTransferDTO.getToAccountType())) {
            //
            SavingsAccount fromSavingsAccount = null;
            Loan toLoanAccount = null;
            if (accountTransferDetails == null) {
                if (accountTransferDTO.getFromSavingsAccount() == null) {
                    fromSavingsAccount = this.savingsAccountAssembler.assembleFrom(accountTransferDTO.getFromAccountId(),
                            backdatedTxnsAllowedTill);
                } else {
                    fromSavingsAccount = accountTransferDTO.getFromSavingsAccount();
                    this.savingsAccountAssembler.setHelpers(fromSavingsAccount);
                }
                if (accountTransferDTO.getLoan() == null) {
                    toLoanAccount = this.loanAccountAssembler.assembleFrom(accountTransferDTO.getToAccountId());
                } else {
                    toLoanAccount = accountTransferDTO.getLoan();
                    this.loanAccountAssembler.setHelpers(toLoanAccount);
                }

            } else {
                fromSavingsAccount = accountTransferDetails.fromSavingsAccount();
                this.savingsAccountAssembler.setHelpers(fromSavingsAccount);
                toLoanAccount = accountTransferDetails.toLoanAccount();
                this.loanAccountAssembler.setHelpers(toLoanAccount);
            }

            final SavingsTransactionBooleanValues transactionBooleanValues = new SavingsTransactionBooleanValues(isAccountTransfer,
                    isRegularTransaction, fromSavingsAccount.isWithdrawalFeeApplicableForTransfer(),
                    AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isInterestTransfer(),
                    accountTransferDTO.isExceptionForBalanceCheck());

            final SavingsAccountTransaction withdrawal = this.savingsAccountDomainService.handleWithdrawal(fromSavingsAccount,
                    accountTransferDTO.getFmt(), accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount(),
                    accountTransferDTO.getPaymentDetail(), transactionBooleanValues, backdatedTxnsAllowedTill);
            this.transactionSubTypeService.markEmiTransfer(withdrawal.getId());

            LoanTransaction loanTransaction;

            ExternalId txnExternalId = accountTransferDTO.getTxnExternalId();
            // Safety net (it might need to generate new one)
            ExternalId externalId = externalIdFactory.create(txnExternalId.getValue());

            if (AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isChargePayment()) {
                loanTransaction = this.loanAccountDomainService.makeChargePayment(toLoanAccount, accountTransferDTO.getChargeId(),
                        accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount(),
                        accountTransferDTO.getPaymentDetail(), null, externalId, accountTransferDTO.getToTransferType(),
                        accountTransferDTO.getLoanInstallmentNumber());

            } else if (AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isLoanDownPayment()) {
                final boolean isRecoveryRepayment = false;
                final Boolean isHolidayValidationDone = false;
                final HolidayDetailDTO holidayDetailDto = null;
                final String chargeRefundChargeType = null;
                loanTransaction = this.loanAccountDomainService.makeRepayment(LoanTransactionType.DOWN_PAYMENT, toLoanAccount,
                        accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount(),
                        accountTransferDTO.getPaymentDetail(), null, externalId, isRecoveryRepayment, chargeRefundChargeType,
                        isAccountTransfer, holidayDetailDto, isHolidayValidationDone);
                toLoanAccount = loanTransaction.getLoan();
            } else if (AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isLoanForeclosure()) {
                // Map unpaid charge LPI onto the schedule before allocation so post-maturity grace-period rows
                // receive the payment instead of booking it as an overpayment (loan 14441 class of bug).
                InstallmentPenaltySyncUtils.syncOutstandingOverduePenaltyOntoSchedule(toLoanAccount);

                loanTransaction = LoanTransaction.repayment(toLoanAccount.getOffice(),
                        Money.of(toLoanAccount.getCurrency(), accountTransferDTO.getTransactionAmount()),
                        accountTransferDTO.getPaymentDetail(), accountTransferDTO.getTransactionDate(), externalId);
                loanTransaction.updateLoan(toLoanAccount);

                LocalDate recalculateFrom = null;
                if (toLoanAccount.isInterestBearingAndInterestRecalculationEnabled()) {
                    recalculateFrom = accountTransferDTO.getTransactionDate();
                }
                final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(toLoanAccount,
                        recalculateFrom, null);

                // Component breakdown must be set before allocation so penalty-only grace-period closures pay LPI,
                // not credit the loan overpaid.
                ForeclosureTransactionBreakdown.applyIfMissing(toLoanAccount, loanTransaction, accountTransferDTO.getTransactionDate());

                toLoanAccount.setLoanSubStatus(LoanSubStatus.FORECLOSED);

                loanDownPaymentHandlerService.handleRepaymentOrRecoveryOrWaiverTransaction(toLoanAccount, loanTransaction,
                        defaultLoanLifecycleStateMachine, null, scheduleGeneratorDTO);
                toLoanAccount = loanTransaction.getLoan();
            } else {
                final boolean isRecoveryRepayment = false;
                final Boolean isHolidayValidationDone = false;
                final HolidayDetailDTO holidayDetailDto = null;
                final String chargeRefundChargeType = null;
                validateBackdatedTransferAllowed(toLoanAccount, accountTransferDTO.getTransactionDate());
                if (!AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isLoanForeclosure()
                        && !AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isChargePayment()
                        && !AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isLoanDownPayment()) {
                    CrossEmiOverdueRepayment.validateRepayment(toLoanAccount, accountTransferDTO.getTransactionDate(),
                            accountTransferDTO.getTransactionAmount());
                }

                // Backdated settlement: waive post-value-date LPI BEFORE the repayment posts (same ordering fix as
                // the create path and the direct-repayment path). Waiving first prevents post-value-date charges
                // from being consumed by the allocation, and — with waive transactions capped at the settlement
                // value date — keeps isChronologicallyLatestRepaymentOrWaiver true so processLatestTransaction
                // runs instead of the full reprocessTransactions that would wipe kept LPI from the penalty cache.
                final AccountTransferType transferType = AccountTransferType.fromInt(accountTransferDTO.getTransferType());
                final boolean keepLaterLpi = !transferType.isLoanForeclosure() && !transferType.isChargePayment()
                        && !transferType.isLoanDownPayment()
                        && keepsLaterLpi(toLoanAccount, accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount());
                if (!transferType.isLoanForeclosure() && !transferType.isChargePayment() && !transferType.isLoanDownPayment()) {
                    if (keepLaterLpi) {
                        this.credXLoanChargeWritePlatformService.waivePostValueDateLpiOnInstallmentsClearedByPartial(toLoanAccount.getId(),
                                accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount());
                        this.credXLoanChargeWritePlatformService.alignSchedulePenaltyForPartialBackdatedRepayment(toLoanAccount.getId(),
                                accountTransferDTO.getTransactionDate());
                        toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccount.getId());
                    } else {
                        final Map<String, Object> waiveSummary = waiveBackdatedSettlementLpi(toLoanAccount.getId(),
                                accountTransferDTO.getTransactionDate());
                        if (waiveSummary != null) {
                            // Reload: waiveBackdatedSettlementLpi uses its own Loan instance; flush is already done.
                            toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccount.getId());
                        }
                        this.credXLoanChargeWritePlatformService.syncOutstandingOverduePenaltyOntoSchedule(toLoanAccount.getId());
                        toLoanAccount = this.loanAccountAssembler.assembleFrom(toLoanAccount.getId());
                    }
                }

                final Loan toLoanForRepayment = toLoanAccount;
                loanTransaction = PartialBackdatedLpiReplay.aligningFrom(keepLaterLpi ? accountTransferDTO.getTransactionDate() : null,
                        () -> this.loanAccountDomainService.makeRepayment(LoanTransactionType.REPAYMENT, toLoanForRepayment,
                                accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount(),
                                accountTransferDTO.getPaymentDetail(), null, externalId, isRecoveryRepayment, chargeRefundChargeType,
                                isAccountTransfer, holidayDetailDto, isHolidayValidationDone));
                toLoanAccount = loanTransaction.getLoan();
                if (keepLaterLpi) {
                    this.credXLoanChargeWritePlatformService.restoreLpiAfterPartialBackdatedRepayment(toLoanAccount.getId(),
                            accountTransferDTO.getTransactionDate());
                }
            }

            accountTransferDetails = this.accountTransferAssembler.assembleSavingsToLoanTransfer(accountTransferDTO, fromSavingsAccount,
                    toLoanAccount, withdrawal, loanTransaction);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferTransactionId = accountTransferDetails.getId();
            this.associatedLoanService.recordEmiTransfer(withdrawal.getId(), toLoanAccount.getId(), loanTransaction.getId());

            if (!AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isLoanForeclosure()) {
                this.businessEventNotifierService
                        .notifyPostBusinessEvent(new SavingsToLoanAccountTransferBusinessEvent(accountTransferDetails));
            }

        } else if (isSavingsToSavingsAccountTransfer(accountTransferDTO.getFromAccountType(), accountTransferDTO.getToAccountType())) {

            SavingsAccount fromSavingsAccount;
            SavingsAccount toSavingsAccount;
            if (accountTransferDetails == null) {
                if (accountTransferDTO.getFromSavingsAccount() == null) {
                    fromSavingsAccount = this.savingsAccountAssembler.assembleFrom(accountTransferDTO.getFromAccountId(),
                            backdatedTxnsAllowedTill);
                } else {
                    fromSavingsAccount = accountTransferDTO.getFromSavingsAccount();
                    this.savingsAccountAssembler.setHelpers(fromSavingsAccount);
                }
                if (accountTransferDTO.getToSavingsAccount() == null) {
                    toSavingsAccount = this.savingsAccountAssembler.assembleFrom(accountTransferDTO.getToAccountId(), false);
                } else {
                    toSavingsAccount = accountTransferDTO.getToSavingsAccount();
                    this.savingsAccountAssembler.setHelpers(toSavingsAccount);
                }
            } else {
                fromSavingsAccount = accountTransferDetails.fromSavingsAccount();
                this.savingsAccountAssembler.setHelpers(fromSavingsAccount);
                toSavingsAccount = accountTransferDetails.toSavingsAccount();
                this.savingsAccountAssembler.setHelpers(toSavingsAccount);
            }

            final SavingsTransactionBooleanValues transactionBooleanValues = new SavingsTransactionBooleanValues(isAccountTransfer,
                    isRegularTransaction, fromSavingsAccount.isWithdrawalFeeApplicableForTransfer(),
                    AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isInterestTransfer(),
                    accountTransferDTO.isExceptionForBalanceCheck());

            LocalDate transactionDate = accountTransferDTO.getTransactionDate();
            if (configurationDomainService.isSavingsInterestPostingAtCurrentPeriodEnd()
                    && configurationDomainService.isNextDayFixedDepositInterestTransferEnabledForPeriodEnd()
                    && AccountTransferType.fromInt(accountTransferDTO.getTransferType()).isInterestTransfer()) {
                transactionDate = transactionDate.plusDays(1);
            }

            final LocalDate transferDate = transactionDate;
            final SavingsAccount transferFromAccount = fromSavingsAccount;
            final SavingsAccount transferToAccount = toSavingsAccount;
            final SavingsAccountTransaction withdrawal = SavingsToSavingsTransferContext
                    .run(() -> this.savingsAccountDomainService.handleWithdrawal(transferFromAccount, accountTransferDTO.getFmt(),
                            transferDate, accountTransferDTO.getTransactionAmount(), accountTransferDTO.getPaymentDetail(),
                            transactionBooleanValues, backdatedTxnsAllowedTill));

            final SavingsAccountTransaction deposit = SavingsToSavingsTransferContext
                    .run(() -> this.savingsAccountDomainService.handleDeposit(transferToAccount, accountTransferDTO.getFmt(), transferDate,
                            accountTransferDTO.getTransactionAmount(), accountTransferDTO.getPaymentDetail(), isAccountTransfer,
                            isRegularTransaction, backdatedTxnsAllowedTill));

            accountTransferDetails = this.accountTransferAssembler.assembleSavingsToSavingsTransfer(accountTransferDTO, fromSavingsAccount,
                    toSavingsAccount, withdrawal, deposit);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferTransactionId = accountTransferDetails.getId();

        } else if (isLoanToSavingsAccountTransfer(accountTransferDTO.getFromAccountType(), accountTransferDTO.getToAccountType())) {

            Loan fromLoanAccount = null;
            SavingsAccount toSavingsAccount = null;
            if (accountTransferDetails == null) {
                if (accountTransferDTO.getLoan() == null) {
                    fromLoanAccount = this.loanAccountAssembler.assembleFrom(accountTransferDTO.getFromAccountId());
                } else {
                    fromLoanAccount = accountTransferDTO.getLoan();
                    this.loanAccountAssembler.setHelpers(fromLoanAccount);
                }
                toSavingsAccount = this.savingsAccountAssembler.assembleFrom(accountTransferDTO.getToAccountId(), backdatedTxnsAllowedTill);
            } else {
                fromLoanAccount = accountTransferDetails.fromLoanAccount();
                this.loanAccountAssembler.setHelpers(fromLoanAccount);
                toSavingsAccount = accountTransferDetails.toSavingsAccount();
                this.savingsAccountAssembler.setHelpers(toSavingsAccount);
            }
            LoanTransaction loanTransaction = null;

            ExternalId txnExternalId = accountTransferDTO.getTxnExternalId();
            // Safety net (it might need to generate new one)
            ExternalId externalId = externalIdFactory.create(txnExternalId.getValue());

            if (LoanTransactionType.DISBURSEMENT.getValue().equals(accountTransferDTO.getFromTransferType())) {
                loanTransaction = this.loanAccountDomainService.makeDisburseTransaction(accountTransferDTO.getFromAccountId(),
                        accountTransferDTO.getTransactionDate(), accountTransferDTO.getTransactionAmount(),
                        accountTransferDTO.getPaymentDetail(), accountTransferDTO.getNoteText(), externalId);
            } else {
                loanTransaction = this.loanAccountDomainService.makeRefund(accountTransferDTO.getFromAccountId(),
                        new CommandProcessingResultBuilder(), accountTransferDTO.getTransactionDate(),
                        accountTransferDTO.getTransactionAmount(), accountTransferDTO.getPaymentDetail(), accountTransferDTO.getNoteText(),
                        externalId);
            }

            BigDecimal netLoanDisbursementAmount = accountTransferDTO.getTransactionAmount();
            if (accountTransferDTO instanceof CustomAccountTransferDTO) {
                BigDecimal netAmount = ((CustomAccountTransferDTO) accountTransferDTO).getNetLoanDisbursementAmount();
                if (netAmount != null) {
                    netLoanDisbursementAmount = netAmount;
                }
            }
            // Keep loan's net disbursal amount consistent with the actual amount deposited to savings
            fromLoanAccount.setNetDisbursalAmount(netLoanDisbursementAmount);

            final SavingsAccountTransaction deposit = this.savingsAccountDomainService.handleDeposit(toSavingsAccount,
                    accountTransferDTO.getFmt(), accountTransferDTO.getTransactionDate(), netLoanDisbursementAmount,
                    accountTransferDTO.getPaymentDetail(), isAccountTransfer, isRegularTransaction, backdatedTxnsAllowedTill);
            markForeclosureRefundDeposit(accountTransferDTO, deposit);
            this.associatedLoanService.recordLoanLink(deposit.getId(), fromLoanAccount.getId());
            accountTransferDetails = this.accountTransferAssembler.assembleLoanToSavingsTransfer(accountTransferDTO, fromLoanAccount,
                    toSavingsAccount, deposit, loanTransaction);
            this.accountTransferDetailRepository.saveAndFlush(accountTransferDetails);
            transferTransactionId = accountTransferDetails.getId();

            // if the savings account is GSIM, update its parent as well
            if (toSavingsAccount.getGsim() != null) {
                GroupSavingsIndividualMonitoring gsim = gsimRepository.findById(toSavingsAccount.getGsim().getId()).orElseThrow();
                BigDecimal currentBalance = gsim.getParentDeposit();
                BigDecimal newBalance = currentBalance.add(netLoanDisbursementAmount);
                gsim.setParentDeposit(newBalance);
                gsimRepository.save(gsim);
            }
        } else {
            throw new GeneralPlatformDomainRuleException("error.msg.accounttransfer.loan.to.loan.not.supported",
                    "Account transfer from loan to another loan is not supported");
        }

        return transferTransactionId;
    }

    /**
     * A null client, including a group or GSIM savings account, is not an internal transfer.
     */
    private static boolean isSameClient(final SavingsAccount fromSavingsAccount, final SavingsAccount toSavingsAccount) {
        if (fromSavingsAccount.getClient() == null || toSavingsAccount.getClient() == null) {
            return false;
        }
        final Long fromClientId = fromSavingsAccount.getClient().getId();
        return fromClientId != null && fromClientId.equals(toSavingsAccount.getClient().getId());
    }

    /**
     * Labels only the savings-side credit created by the custom foreclosure prepaid-income refund. The loan refund and
     * account transfer remain standard Fineract transactions; this marker is display metadata needed to distinguish the
     * foreclosure undo from ordinary deposits without changing LPI reversal, repayment, reprocessing, or balance logic.
     */
    private void markForeclosureRefundDeposit(final AccountTransferDTO accountTransferDTO, final SavingsAccountTransaction savingsDeposit) {
        if (LoanTransactionType.REFUND.getValue().equals(accountTransferDTO.getFromTransferType())
                && CredXSavingsTransactionSubTypeService.FORECLOSURE_REFUND_DESCRIPTION.equals(accountTransferDTO.getDescription())) {
            this.transactionSubTypeService.markForeclosureRefund(savingsDeposit.getId());
        }
    }

    @Override
    public Optional<AccountTransferTransaction> getToLoanTransactionFromAccountTransferId(Long accountTransferId) {
        AccountTransferDetails accountTransferDetails = this.accountTransferDetailRepository.findById(accountTransferId)
                .orElseThrow(() -> new GeneralPlatformDomainRuleException("error.msg.accounttransfer.not.found",
                        "Account transfer with id " + accountTransferId + " not found"));
        return accountTransferDetails.getAccountTransferTransactions().stream()
                .filter(t -> t.getToLoanTransaction() != null && !t.isReversed()).findFirst();

    }
}
