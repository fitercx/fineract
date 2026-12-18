package com.crediblex.fineract.portfolio.loanaccount.service;

import com.crediblex.fineract.portfolio.loanaccount.data.CustomAccountingBridgeDataDTO;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.antlr.v4.runtime.misc.NotNull;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.config.TaskExecutorConstant;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.core.service.MathUtil;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanAccrualAdjustmentTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanAccrualTransactionCreatedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeLoanTransactionDTO;
import org.apache.fineract.portfolio.loanaccount.data.AccrualChargeData;
import org.apache.fineract.portfolio.loanaccount.data.AccrualPeriodData;
import org.apache.fineract.portfolio.loanaccount.data.AccrualPeriodsData;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanInterestRecalculationDetails;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleGeneratorFactory;
import org.apache.fineract.portfolio.loanaccount.mapper.LoanAccountingBridgeMapper;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualTransactionBusinessEventService;
import org.apache.fineract.portfolio.loanaccount.service.LoanAccrualsProcessingServiceImpl;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Primary
public class CustomLoanAccrualProcessingServiceImpl extends LoanAccrualsProcessingServiceImpl {

    public CustomLoanAccrualProcessingServiceImpl(ExternalIdFactory externalIdFactory,
            BusinessEventNotifierService businessEventNotifierService, ConfigurationDomainService configurationDomainService,
            LoanRepositoryWrapper loanRepositoryWrapper,
            LoanAccrualTransactionBusinessEventService loanAccrualTransactionBusinessEventService,
            JournalEntryWritePlatformService journalEntryWritePlatformService, LoanTransactionRepository loanTransactionRepository,
            LoanScheduleGeneratorFactory loanScheduleFactory,
            @Qualifier(TaskExecutorConstant.CONFIGURABLE_TASK_EXECUTOR_BEAN_NAME) ThreadPoolTaskExecutor taskExecutor,
            TransactionTemplate transactionTemplate, LoanAccountingBridgeMapper loanAccountingBridgeMapper) {
        super(externalIdFactory, businessEventNotifierService, configurationDomainService, loanRepositoryWrapper,
                loanAccrualTransactionBusinessEventService, journalEntryWritePlatformService, loanTransactionRepository,
                loanScheduleFactory, taskExecutor, transactionTemplate, loanAccountingBridgeMapper);
    }

    @Override
    protected void addAccruals(@NotNull final Loan loan, @NotNull LocalDate tillDate, final boolean periodic, final boolean isFinal,
            final boolean addJournal, final boolean chargeOnDueDate) {
        if ((!isFinal && !loan.isOpen()) || loan.isNpa() || loan.isChargedOff()
                || !loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            return;
        }

        final LoanInterestRecalculationDetails recalculationDetails = loan.getLoanInterestRecalculationDetails();
        if (recalculationDetails != null && recalculationDetails.isCompoundingToBePostedAsTransaction()) {
            return;
        }
        final List<LoanTransaction> existingAccruals = retrieveListOfAccrualTransactions(loan);
        final LocalDate lastDueDate = loan.getLastLoanRepaymentScheduleInstallment().getDueDate();
        reverseTransactionsAfter(existingAccruals, lastDueDate, addJournal);
        ensureAccrualTransactionMappings(loan, existingAccruals, chargeOnDueDate);
        final boolean isFactorRateEnabled = loan.isFactorRateEnabled();
        if (DateUtils.isAfter(tillDate, lastDueDate) && !isFactorRateEnabled) {
            tillDate = lastDueDate;
        }

        final boolean progressiveAccrual = isProgressiveAccrual(loan);
        final LocalDate accruedTill = loan.getAccruedTill();
        final LocalDate businessDate = DateUtils.getBusinessLocalDate();
        final LocalDate accrualDate = isFinal
                ? (progressiveAccrual ? (DateUtils.isBefore(lastDueDate, businessDate) ? lastDueDate : businessDate)
                        : getFinalAccrualTransactionDate(loan))
                : tillDate;
        if (progressiveAccrual && accruedTill != null && !DateUtils.isAfter(tillDate, accruedTill)) {
            if (isFinal) {
                reverseTransactionsAfter(existingAccruals, accrualDate, addJournal);
            } else if (existingAccruals.stream().anyMatch(t -> !t.isReversed() && !DateUtils.isBefore(t.getDateOf(), accrualDate))) {
                return;
            }
        }

        final AccrualPeriodsData accrualPeriods = calculateAccrualAmounts(loan, tillDate, periodic, isFinal, chargeOnDueDate);
        final boolean mergeTransactions = isFinal || progressiveAccrual;
        final MonetaryCurrency currency = loan.getLoanProductRelatedDetail().getCurrency();
        List<LoanTransaction> accrualTransactions = new ArrayList<>();
        Money totalInterestPortion = null;
        LoanTransaction mergeAccrualTransaction = null;
        LoanTransaction mergeAdjustTransaction = null;
        for (AccrualPeriodData period : accrualPeriods.getPeriods()) {
            final Money interestAccruable = MathUtil.nullToZero(period.getInterestAccruable(), currency);
            final Money interestPortion = MathUtil.minus(interestAccruable, period.getInterestAccrued());
            final Money feeAccruable = MathUtil.nullToZero(period.getFeeAccruable(), currency);
            final Money feePortion = MathUtil.minus(feeAccruable, period.getFeeAccrued());
            final Money penaltyAccruable = MathUtil.nullToZero(period.getPenaltyAccruable(), currency);
            // Net (accruable - accrued) lets an over-accrued penalty cancel a new one on the transaction portion,
            // while paid-by rows drop the negative. Accounting then rejects the transaction (LMS-193).
            // Fees stay on the net. The excess adjustment is penalties only.
            final ChargePortions penaltyPortions = splitChargePortions(period, currency, true);
            final boolean hasAccrual = !MathUtil.isEmpty(interestPortion) || !MathUtil.isEmpty(feePortion)
                    || !MathUtil.isEmpty(penaltyPortions.positive);
            final boolean hasPenaltyAdjustment = !MathUtil.isEmpty(penaltyPortions.excess);
            if (!hasAccrual && !hasPenaltyAdjustment) {
                continue;
            }
            if (mergeTransactions) {
                totalInterestPortion = MathUtil.plus(totalInterestPortion, interestPortion);
                if (progressiveAccrual) {
                    final Money feeAdjustmentPortion = MathUtil.negate(feePortion);
                    if (!MathUtil.isEmpty(feeAdjustmentPortion) || hasPenaltyAdjustment) {
                        mergeAdjustTransaction = createOrMergeAccrualTransaction(loan, mergeAdjustTransaction, accrualDate, period,
                                accrualTransactions, null, feeAdjustmentPortion, penaltyPortions.excess, null, true);
                    }
                } else if (hasPenaltyAdjustment) {
                    mergeAdjustTransaction = createOrMergeAccrualTransaction(loan, mergeAdjustTransaction, accrualDate, period,
                            accrualTransactions, null, null, penaltyPortions.excess, null, true);
                }
                if (hasAccrual) {
                    mergeAccrualTransaction = createOrMergeAccrualTransaction(loan, mergeAccrualTransaction, accrualDate, period,
                            accrualTransactions, null, feePortion, penaltyPortions.positive, null, false);
                }
            } else {
                final LocalDate dueDate = period.getDueDate();
                if (!isFinal && DateUtils.isAfter(dueDate, tillDate) && DateUtils.isBefore(tillDate, accruedTill)) {
                    continue;
                }
                final LocalDate periodAccrualDate = DateUtils.isBefore(dueDate, accrualDate) ? dueDate : accrualDate;
                if (hasAccrual) {
                    final LoanTransaction accrualTransaction = addAccrualTransaction(loan, periodAccrualDate, period, interestPortion,
                            feePortion, penaltyPortions.positive, null, false);
                    if (accrualTransaction != null) {
                        accrualTransactions.add(accrualTransaction);
                    }
                }
                if (hasPenaltyAdjustment) {
                    // Run date, not the installment due date, so a closed period or an already-synced month is not hit.
                    final LoanTransaction adjustmentTransaction = addAccrualTransaction(loan, accrualDate, period, null, null,
                            penaltyPortions.excess, null, true);
                    if (adjustmentTransaction != null) {
                        accrualTransactions.add(adjustmentTransaction);
                    }
                }
            }
            final LoanRepaymentScheduleInstallment installment = loan.fetchRepaymentScheduleInstallment(period.getInstallmentNumber());
            installment.updateAccrualPortion(interestAccruable, feeAccruable, penaltyAccruable);
        }
        if (mergeTransactions && !MathUtil.isEmpty(totalInterestPortion)) {
            if (progressiveAccrual) {
                final Money interestAdjustmentPortion = MathUtil.negate(totalInterestPortion);
                createOrMergeAccrualTransaction(loan, mergeAdjustTransaction, accrualDate, null, accrualTransactions,
                        interestAdjustmentPortion, null, null, null, true);
            }
            createOrMergeAccrualTransaction(loan, mergeAccrualTransaction, accrualDate, null, accrualTransactions, totalInterestPortion,
                    null, null, null, false);
        }
        if (accrualTransactions.isEmpty()) {
            return;
        }

        if (!isFinal || progressiveAccrual) {
            loan.setAccruedTill(isFinal ? accrualDate : tillDate);
        }

        accrualTransactions = loanTransactionRepository.saveAll(accrualTransactions);
        loanTransactionRepository.flush();

        if (addJournal) {
            final List<AccountingBridgeLoanTransactionDTO> newTransactionDTOs = new ArrayList<>();
            for (LoanTransaction accrualTransaction : accrualTransactions) {
                final LoanTransactionBusinessEvent businessEvent = accrualTransaction.isAccrual()
                        ? new LoanAccrualTransactionCreatedBusinessEvent(accrualTransaction)
                        : new LoanAccrualAdjustmentTransactionBusinessEvent(accrualTransaction);
                businessEventNotifierService.notifyPostBusinessEvent(businessEvent);
                final AccountingBridgeLoanTransactionDTO transactionDTO = loanAccountingBridgeMapper
                        .mapToLoanTransactionData(accrualTransaction, currency.getCode());
                newTransactionDTOs.add(transactionDTO);
            }
            final CustomAccountingBridgeDataDTO accountingBridgeData = new CustomAccountingBridgeDataDTO(loan.getId(),
                    loan.getLoanProduct().getId(), loan.getOfficeId(), loan.getCurrencyCode(), loan.getSummary().getTotalInterestCharged(),
                    loan.isNoneOrCashOrUpfrontAccrualAccountingEnabledOnLoanProduct(),
                    loan.isUpfrontAccrualAccountingEnabledOnLoanProduct(), loan.isPeriodicAccrualAccountingEnabledOnLoanProduct(), false,
                    false, false, null, newTransactionDTOs, null);

            if (loan.isFactorRateEnabled()) {
                accountingBridgeData.setFactorRateEnabled(true);
            }
            // Populate LOC receivable flags for proper accounting treatment
            boolean isLocReceivable = loan.getLoanProduct().isEnableLocReceivable()
                    && loan.isPeriodicAccrualAccountingEnabledOnLoanProduct();
            if (isLocReceivable) {
                accountingBridgeData.setLocReceivable(true);
                accountingBridgeData.setTotalContractualInterest(
                        loan.getSummary().getTotalInterestCharged() != null ? loan.getSummary().getTotalInterestCharged()
                                : BigDecimal.ZERO);
                // Note: For accruals, we don't need fee amounts as fees are not accrued for LOC receivable
                accountingBridgeData.setTotalDisbursementFees(BigDecimal.ZERO);
                accountingBridgeData.setTotalDisbursementFeesTax(BigDecimal.ZERO);
            }

            this.journalEntryWritePlatformService.createJournalEntriesForLoan(accountingBridgeData);
        }
    }

    /**
     * Positive is what this run should accrue. Excess is what is already accrued above the charge amount and must be
     * posted as an accrual adjustment, per charge, so the transaction portion matches the paid-by rows.
     */
    private ChargePortions splitChargePortions(final AccrualPeriodData period, final MonetaryCurrency currency, final boolean penalty) {
        Money positive = Money.zero(currency);
        Money excess = Money.zero(currency);
        for (AccrualChargeData charge : period.getCharges()) {
            if (charge.isPenalty() != penalty) {
                continue;
            }
            final Money accruable = MathUtil.nullToZero(charge.getChargeAccruable(), currency);
            final Money accrued = MathUtil.nullToZero(charge.getChargeAccrued(), currency);
            final Money delta = MathUtil.minus(accruable, accrued);
            if (MathUtil.isGreaterThanZero(delta)) {
                positive = positive.plus(delta);
            } else if (MathUtil.isLessThanZero(delta)) {
                excess = excess.plus(MathUtil.negate(delta));
            }
        }
        return new ChargePortions(positive, excess);
    }

    private static final class ChargePortions {

        private final Money positive;
        private final Money excess;

        private ChargePortions(final Money positive, final Money excess) {
            this.positive = positive;
            this.excess = excess;
        }
    }
}
