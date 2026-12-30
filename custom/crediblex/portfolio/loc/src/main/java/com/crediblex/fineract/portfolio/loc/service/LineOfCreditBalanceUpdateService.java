package com.crediblex.fineract.portfolio.loc.service;

import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditTransaction;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditTransactionRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditTransactionType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Component
@RequiredArgsConstructor
public class LineOfCreditBalanceUpdateService {

    private final LineOfCreditTransactionRepository lineOfCreditTransactionRepository;
    private final JdbcTemplate jdbcTemplate;

    /**
     * Computes and updates Line of Credit balance upon loan transactions (disbursement/repayment/refund/foreclosure).
     * This method: 1. Automatically adjusts the available LOC balance upon transactions 2. Updates the LOC consumed
     * amount accordingly 3. Creates and persists a LOC transaction history record with transaction metadata 4. Handles
     * backdated transactions by triggering recomputation of subsequent balances
     *
     * @param loanId
     *            the loan ID
     * @param amount
     *            the transaction amount (should be the approved_principal from the loan for disbursements)
     * @param lineOfCredit
     *            the line of credit parameters containing LOC details
     * @param transactionDate
     *            the transaction date
     * @param lineOfCreditTransactionType
     *            the type of transaction (disbursement, repayment, refund, etc.)
     */
    @Transactional
    public void computeLocBalance(Long loanId, BigDecimal amount, LineOfCredit lineOfCredit, LocalDate transactionDate,
            LineOfCreditTransactionType lineOfCreditTransactionType) {
        computeLocBalance(loanId, null, amount, lineOfCredit, transactionDate, lineOfCreditTransactionType);
    }

    /**
     * Overloaded method that includes loan transaction ID for better traceability and audit purposes.
     *
     * <p>
     * This version should be used when you have access to the specific loan transaction ID (e.g., from
     * LoanTransaction.getId()). The loanTransactionId enables direct linking between LOC transactions and loan
     * transactions, improving audit trails and making it easier to trace LOC balance changes back to specific loan
     * operations.
     * </p>
     *
     * <p>
     * Use this overload when:
     * <ul>
     * <li>Processing loan disbursements, repayments, or other loan-related transactions where the transaction ID is
     * available</li>
     * <li>You need to maintain a direct relationship between LOC transactions and loan transactions for reporting or
     * reconciliation</li>
     * <li>Creating audit trails that require transaction-level traceability</li>
     * </ul>
     * </p>
     *
     * <p>
     * Use the original method (without loanTransactionId) when:
     * <ul>
     * <li>The loan transaction ID is not available or not relevant</li>
     * <li>Processing non-loan transactions (e.g., manual LOC adjustments)</li>
     * <li>Maintaining backward compatibility with existing code</li>
     * </ul>
     * </p>
     *
     * @param loanId
     *            the loan ID
     * @param loanTransactionId
     *            the loan transaction ID for traceability (can be null for non-loan transactions or when not available)
     * @param amount
     *            the transaction amount (should be the approved_principal from the loan for disbursements)
     * @param lineOfCredit
     *            the line of credit parameters containing LOC details
     * @param transactionDate
     *            the transaction date
     * @param lineOfCreditTransactionType
     *            the type of transaction (disbursement, repayment, refund, etc.)
     */
    @Transactional
    public void computeLocBalance(Long loanId, Long loanTransactionId, BigDecimal amount, LineOfCredit lineOfCredit,
            LocalDate transactionDate, LineOfCreditTransactionType lineOfCreditTransactionType) {

        if (lineOfCredit == null) {
            return;
        }

        BigDecimal currentAvailableBalance = lineOfCredit.getSummary().getAvailableBalance();

        // Fetch the latest transaction once and reuse it throughout the method
        Optional<LineOfCreditTransaction> latestTransaction = lineOfCreditTransactionRepository
                .findLatestTransaction(lineOfCredit.getId(), PageRequest.of(0, 1)).stream().findFirst();

        LocalDate latestTransactionDate = latestTransaction.map(LineOfCreditTransaction::getTransactionDate).orElse(LocalDate.MIN);

        boolean isBackdatedTransaction = transactionDate.isBefore(latestTransactionDate);

        // 1. Check for insufficient balance (only relevant for real-time disbursements)
        if (lineOfCreditTransactionType.isDecrementTransaction() && currentAvailableBalance.compareTo(amount) < 0
                && !isBackdatedTransaction) {

            throw new PlatformApiDataValidationException("error.msg.loc.insufficient.balance",
                    "Insufficient line of credit balance for disbursement", "disbursementAmount", amount);
        }

        // We take the happy path first when there is no backdated transaction.
        if (!isBackdatedTransaction) {
            // Validate balance consistency before processing using the already fetched latest transaction
            validateBalanceConsistency(lineOfCredit.getId(), currentAvailableBalance, latestTransaction);

            // For increment transactions (repayments), check if reconciliation is needed before updating
            if (lineOfCreditTransactionType.isIncrementTransaction() && !lineOfCreditTransactionType.isBalanceIncrement()) {
                validateAndReconcileIfNeeded(lineOfCredit, amount, loanId);
            }

            // Snapshot the consumed amount BEFORE mutating the summary. createTransactionRecord() used to re-derive
            // this from lineOfCredit.getSummary() AFTER updateLocSummaryBalances() had already mutated it in place,
            // which corrupted the consumed_amount_before/consumed_amount_after audit columns on every ledger row
            // (e.g. a REPAYMENT or FORECLOSURE showing no change, or a second transaction on the same LOC showing a
            // "before" that was actually the previous transaction's "after"). The live m_line_of_credit balance
            // columns were never affected by this - only the transaction ledger's audit trail was wrong.
            BigDecimal consumedAmountBeforeTx = lineOfCredit.getSummary().getConsumedAmount();

            updateLocSummaryBalances(lineOfCredit, amount, lineOfCreditTransactionType, loanId, loanTransactionId);

            // RECEIVABLE LOCs consume expected P+I at disbursement, but repayments historically passed the full loan
            // transaction amount (including late-payment penalties / residual amounts never added to consumed). That
            // understates consumed and overstates available (FGF LOC 2294: AED 3,821.25 drift). After the incremental
            // update, re-anchor RECEIVABLE exposure to SUM(total_outstanding_derived) so the ledger "after" values
            // match true drawdown exposure. PAYABLE keeps principal-outstanding reconciliation (LMS-106).
            if (shouldReconcileReceivableExposure(lineOfCredit, loanId, lineOfCreditTransactionType)) {
                reconcileConsumedAmountFromLoanData(lineOfCredit);
            }

            // Use the actual updated balance from LOC summary (which may have been capped at maximum)
            // instead of calculating from the old balance, to ensure transaction record matches actual state
            BigDecimal actualAvailableBalanceAfter = lineOfCredit.getSummary().getAvailableBalance();
            BigDecimal consumedAmountAfterTx = lineOfCredit.getSummary().getConsumedAmount();

            LineOfCreditTransaction transaction = createTransactionRecord(lineOfCredit, loanId, loanTransactionId, amount,
                    currentAvailableBalance, actualAvailableBalanceAfter, transactionDate, lineOfCreditTransactionType,
                    consumedAmountBeforeTx, consumedAmountAfterTx);

            // Set backdated flag for auditing
            transaction.setIsBackdatedEntry(false);

            lineOfCreditTransactionRepository.saveAndFlush(transaction);
        }

        // 5. Trigger Re-computation if Backdated
        if (isBackdatedTransaction) {
            // First, create and save the new backdated transaction with placeholder balances
            // The actual balances will be corrected during recomputation
            LineOfCreditTransaction backdatedTransaction = createTransactionRecord(lineOfCredit, loanId, loanTransactionId, amount,
                    BigDecimal.ZERO, BigDecimal.ZERO, transactionDate, lineOfCreditTransactionType, null, null);
            backdatedTransaction.setIsBackdatedEntry(true);
            // Reset consumed amount fields as they will be recalculated during recomputation
            backdatedTransaction.setConsumedAmountBefore(null);
            backdatedTransaction.setConsumedAmountAfter(null);
            lineOfCreditTransactionRepository.saveAndFlush(backdatedTransaction);

            // We now have to recalculate all transactions from the backdated date onwards
            recomputeLocSummaryFromDate(transactionDate, lineOfCredit);
        }

        // Final validation: Ensure consumed amount is never negative (defensive check)
        if (lineOfCredit.getSummary().getConsumedAmount().compareTo(BigDecimal.ZERO) < 0) {
            log.error(
                    "LOC consumed amount is negative after transaction. LOC ID: {}, Loan ID: {}, Loan Transaction ID: {}, "
                            + "Consumed amount: {}. This should not happen after graceful handling. Attempting reconciliation.",
                    lineOfCredit.getId(), loanId, loanTransactionId, lineOfCredit.getSummary().getConsumedAmount());

            // Attempt reconciliation as a last resort
            try {
                reconcileConsumedAmountFromLoanData(lineOfCredit);
                log.info("Successfully reconciled LOC consumed amount for LOC ID: {}", lineOfCredit.getId());
            } catch (Exception e) {
                log.error("Failed to reconcile LOC consumed amount for LOC ID: {}", lineOfCredit.getId(), e);
                throw new PlatformApiDataValidationException("error.msg.loc.consumed.amount.negative", """
                        Consumed amount cannot be negative.
                        LOC ID: %d, Loan ID: %s, Consumed amount: %s.
                        Reconciliation attempt failed: %s
                        """.formatted(lineOfCredit.getId(), loanId, lineOfCredit.getSummary().getConsumedAmount(), e.getMessage()),
                        "consumedAmount", e, lineOfCredit.getSummary().getConsumedAmount());
            }
        }
    }

    /**
     * Validates and reconciles LOC consumed amount if needed before processing a repayment transaction. This preventive
     * check helps avoid negative consumed amount errors by ensuring data consistency.
     *
     * @param lineOfCredit
     *            The line of credit to validate
     * @param repaymentAmount
     *            The repayment amount being processed
     * @param loanId
     *            The loan ID for context (can be null)
     */
    private void validateAndReconcileIfNeeded(LineOfCredit lineOfCredit, BigDecimal repaymentAmount, Long loanId) {
        BigDecimal currentConsumedAmount = lineOfCredit.getSummary().getConsumedAmount();

        // If repayment amount exceeds current consumed amount, check if reconciliation is needed
        if (repaymentAmount.compareTo(currentConsumedAmount) > 0) {
            log.warn("""
                    Repayment amount ({}) exceeds current LOC consumed amount ({}) for LOC ID: {}, Loan ID: {}.
                    Attempting reconciliation to ensure data consistency.
                    """, repaymentAmount, currentConsumedAmount, lineOfCredit.getId(), loanId);

            try {
                BigDecimal reconciledConsumedAmount = reconcileConsumedAmountFromLoanData(lineOfCredit);
                log.info("Reconciled LOC consumed amount. LOC ID: {}, Loan ID: {}, Old consumed: {}, New consumed: {}",
                        lineOfCredit.getId(), loanId, currentConsumedAmount, reconciledConsumedAmount);

                // After reconciliation, check again if repayment would still cause negative balance
                if (repaymentAmount.compareTo(reconciledConsumedAmount) > 0) {
                    log.warn("""
                            After reconciliation, repayment amount ({}) still exceeds LOC consumed amount ({})
                            for LOC ID: {}, Loan ID: {}. This will be handled gracefully by capping at zero.
                            """, repaymentAmount, reconciledConsumedAmount, lineOfCredit.getId(), loanId);
                }
            } catch (Exception e) {
                log.error("""
                        Failed to reconcile LOC consumed amount before repayment.
                        LOC ID: {}, Loan ID: {}. Will proceed with graceful handling.
                        """, lineOfCredit.getId(), loanId, e);
                // Don't throw - let the graceful handling in updateLocSummaryBalances deal with it
            }
        }
    }

    /**
     * Updates LOC summary balances based on transaction type.
     *
     * <p>
     * This method includes preventive validation and graceful handling to prevent negative consumed amounts. If a
     * repayment would cause consumed amount to go negative, it will: 1. Log a warning with detailed context 2. Cap the
     * consumed amount at zero (graceful degradation) 3. Adjust the available balance accordingly to maintain data
     * consistency
     * </p>
     *
     * @param lineOfCredit
     *            The line of credit to update
     * @param amount
     *            The transaction amount
     * @param type
     *            The transaction type
     * @param loanId
     *            The loan ID (for logging context, can be null)
     * @param loanTransactionId
     *            The loan transaction ID (for logging context, can be null)
     */
    private void updateLocSummaryBalances(LineOfCredit lineOfCredit, BigDecimal amount, LineOfCreditTransactionType type, Long loanId,
            Long loanTransactionId) {
        BigDecimal currentAvailableBalance = lineOfCredit.getSummary().getAvailableBalance();
        BigDecimal currentConsumedAmount = lineOfCredit.getSummary().getConsumedAmount();

        if (type.isDecrementTransaction()) {
            // Disbursement reduces available balance and increases consumed amount
            BigDecimal newAvailableBalance = currentAvailableBalance.subtract(amount);
            if (!type.isBalanceDecrement()) {
                BigDecimal newConsumedAmount = currentConsumedAmount.add(amount);
                lineOfCredit.getSummary().setConsumedAmount(newConsumedAmount);
            }

            lineOfCredit.getSummary().setAvailableBalance(newAvailableBalance);

            BigDecimal totalIncrement = type.isDisbursement() ? BigDecimal.ONE : BigDecimal.ZERO;

            if (type.isDisbursement()) {
                lineOfCredit.getSummary()
                        .setTotalDrawDownCountDerived(lineOfCredit.getSummary().getTotalDrawDownCountDerived().add(totalIncrement));
            }
        } else if (type.isIncrementTransaction()) {
            // Repayments, refunds, and foreclosures increase available balance
            BigDecimal repaymentAmount = amount;
            // Decrease consumed amount to maintain constraint: available_balance + consumed_amount = maximum_amount
            // This applies to: repayments, reversals, refunds, undo disbursements, write-offs, and foreclosures
            // Note: For INCREMENT (balance increment), consumed_amount should not change as it represents a limit
            // increase
            if (!type.isBalanceIncrement()) {
                // PREVENTIVE VALIDATION: Check if repayment amount exceeds current consumed amount
                if (repaymentAmount.compareTo(currentConsumedAmount) > 0) {
                    BigDecimal excessAmount = repaymentAmount.subtract(currentConsumedAmount);
                    log.warn("""
                            LOC consumed amount would go negative.
                            LOC ID: {}, Loan ID: {}, Loan Transaction ID: {},
                            Current consumed amount: {}, Repayment amount: {}, Excess amount: {}, Transaction type: {}.
                            Capping consumed amount at zero. Excess repayment amount ({}) cannot be applied to available balance
                            as it would exceed maximum LOC limit. This may indicate a data inconsistency.
                            """, lineOfCredit.getId(), loanId, loanTransactionId, currentConsumedAmount, repaymentAmount, excessAmount,
                            type, excessAmount);

                    // Graceful handling: Cap consumed amount at zero
                    // Set available balance using constraint:
                    // available = effectiveDrawableLimit - consumed = (creditLimit - blockedAmount) - 0
                    // This ensures we don't lose the excess amount silently - it's logged as a warning
                    lineOfCredit.getSummary().setConsumedAmount(BigDecimal.ZERO);
                    BigDecimal newAvailableBalance = lineOfCredit.getEffectiveDrawableLimit();
                    lineOfCredit.getSummary().setAvailableBalance(newAvailableBalance);
                } else {
                    // Normal case: consumed amount can be reduced without going negative
                    BigDecimal newConsumedAmount = currentConsumedAmount.subtract(repaymentAmount);
                    lineOfCredit.getSummary().setConsumedAmount(newConsumedAmount);
                    // Increase available balance by the repayment amount
                    BigDecimal newAvailableBalance = currentAvailableBalance.add(repaymentAmount);
                    lineOfCredit.getSummary().setAvailableBalance(newAvailableBalance);
                }
            } else {
                // For balance increment (limit increase), only increase available balance
                BigDecimal newAvailableBalance = currentAvailableBalance.add(amount);
                lineOfCredit.getSummary().setAvailableBalance(newAvailableBalance);
            }
        }
    }

    /**
     * Calculates the balance after transaction for recording purposes
     */
    private BigDecimal calculateTransactionBalanceAfter(BigDecimal currentAvailableBalance, BigDecimal amount,
            LineOfCreditTransactionType loanTransactionType) {
        if (loanTransactionType.isDecrementTransaction()) {
            return currentAvailableBalance.subtract(amount);

        } else if (loanTransactionType.isIncrementTransaction()) {
            return currentAvailableBalance.add(amount);
        } else {
            return currentAvailableBalance;
        }
    }

    /**
     * Creates the appropriate transaction record based on transaction type.
     *
     * @param consumedAmountBefore
     *            the LOC's consumed amount immediately BEFORE this transaction was applied to the summary (null for the
     *            backdated placeholder row, which is corrected by recomputeLocSummaryFromDate)
     * @param consumedAmountAfter
     *            the LOC's consumed amount immediately AFTER this transaction was applied to the summary (null for the
     *            backdated placeholder row)
     */
    private LineOfCreditTransaction createTransactionRecord(LineOfCredit lineOfCredit, Long loanId, Long loanTransactionId,
            BigDecimal amount, BigDecimal balanceBefore, BigDecimal balanceAfter, LocalDate transactionDate,
            LineOfCreditTransactionType loanTransactionType, BigDecimal consumedAmountBefore, BigDecimal consumedAmountAfter) {

        // Generate reference number based on transaction type
        // For loan-related transactions, include loan ID; for LOC operations (INCREMENT/DECREMENT), use LOC ID
        final String referenceNumber;
        if (loanId != null && (loanTransactionType.isDisbursement() || loanTransactionType.isRepayment() || loanTransactionType.isRefund()
                || loanTransactionType.isReversal() || loanTransactionType.isUndoDisbursement() || loanTransactionType.isForeclosure()
                || loanTransactionType.isWriteOff())) {
            referenceNumber = "LOAN_" + loanId + "_" + loanTransactionType.name();
        } else {
            // For INCREMENT/DECREMENT or other non-loan transactions
            referenceNumber = "LOC_" + lineOfCredit.getId() + "_" + loanTransactionType.name();
        }

        LineOfCreditTransaction transaction = LineOfCreditTransaction.newTransactionInstance(lineOfCredit, amount, balanceBefore,
                balanceAfter, transactionDate, referenceNumber, loanTransactionType);

        // Set additional audit fields
        // Only set loanId and loanTransactionId for loan-related transactions (null for INCREMENT/DECREMENT)
        transaction.setLoanId(loanId);
        transaction.setLoanTransactionId(loanTransactionId);
        transaction.setConsumedAmountBefore(consumedAmountBefore);
        transaction.setConsumedAmountAfter(consumedAmountAfter);

        return transaction;
    }

    /**
     * Fetches transactions for the LOC from the given date forward, and re-applies their effects chronologically to
     * correct the LOC Summary. This method is optimized to fetch only transactions from the day before startDate
     * onwards.
     */
    private void recomputeLocSummaryFromDate(LocalDate startDate, LineOfCredit lineOfCredit) {

        // 1. Find the single last transaction strictly before startDate (baseline)
        Optional<LineOfCreditTransaction> lastTransactionBeforeStartOpt = lineOfCreditTransactionRepository
                .findLastTransactionBeforeDate(lineOfCredit.getId(), startDate, PageRequest.of(0, 1)).stream().findFirst();

        // 2. Fetch all transactions from startDate onward (these are the ones we will re-apply)
        List<LineOfCreditTransaction> transactionsFromStartDate = lineOfCreditTransactionRepository
                .findByLineOfCreditIdAndTransactionDateGreaterThanOrEqualTo(lineOfCredit.getId(), startDate);

        // Ensure chronological order (oldest -> newest). If transactionDate can be same for multiple txs,
        // add a tiebreaker (e.g., id) for deterministic application.
        transactionsFromStartDate
                .sort(Comparator.comparing(LineOfCreditTransaction::getTransactionDate).thenComparing(LineOfCreditTransaction::getId));

        // 3. Derive baseline (available balance and drawdown count) as of startDate
        BigDecimal baseAvailableBalance;
        BigDecimal baseTotalDrawDownCount;

        if (lastTransactionBeforeStartOpt.isPresent()) {
            LineOfCreditTransaction lastBefore = lastTransactionBeforeStartOpt.get();
            baseAvailableBalance = lastBefore.getBalanceAfter();
            baseTotalDrawDownCount = BigDecimal
                    .valueOf(lineOfCreditTransactionRepository.countByLineOfCreditIdAndTransactionDateLessThanAndTransactionType(
                            lineOfCredit.getId(), startDate, LineOfCreditTransactionType.DISBURSEMENT));
        } else {
            // No history before startDate: begin from effective drawable limit (creditLimit - blockedAmount)
            baseAvailableBalance = lineOfCredit.getEffectiveDrawableLimit();
            baseTotalDrawDownCount = BigDecimal.ZERO;
        }

        BigDecimal baseConsumedAmount = lineOfCredit.getMaximumAmount().subtract(baseAvailableBalance);

        // 4. Start running values from the baseline
        BigDecimal runningAvailableBalance = baseAvailableBalance;
        BigDecimal runningConsumedAmount = baseConsumedAmount;
        BigDecimal totalDrawDownCount = baseTotalDrawDownCount;

        List<LineOfCreditTransaction> transactionsToSave = new ArrayList<>();

        // 5. Re-apply only transactions that are >= startDate (no overlap with baseline)
        for (LineOfCreditTransaction tx : transactionsFromStartDate) {
            BigDecimal transactionAmount = tx.getAmount();
            BigDecimal balanceBefore = runningAvailableBalance;

            if (tx.getTransactionType().isDecrementTransaction()) {
                if (runningAvailableBalance.compareTo(transactionAmount) < 0) {

                    throw new PlatformApiDataValidationException("error.msg.loc.insufficient.balance",
                            "LOC transaction history error: Insufficient balance during re-computation for Tx ID:" + tx.getId(), List.of());

                }
                runningAvailableBalance = runningAvailableBalance.subtract(transactionAmount);
                if (!tx.getTransactionType().isBalanceDecrement()) {
                    runningConsumedAmount = runningConsumedAmount.add(transactionAmount);
                }

                // Only increment drawdown count for actual disbursements, not for other decrement types
                if (tx.getTransactionType().isDisbursement()) {
                    totalDrawDownCount = totalDrawDownCount.add(BigDecimal.ONE);
                }
            } else if (tx.getTransactionType().isIncrementTransaction()) {
                runningAvailableBalance = runningAvailableBalance.add(transactionAmount);

                // Decrease consumed amount to maintain constraint: available_balance + consumed_amount = maximum_amount
                // This applies to: repayments, reversals, refunds, undo disbursements, write-offs, and foreclosures
                // Note: For INCREMENT (balance increment), consumed_amount should not change as it represents a limit
                // increase
                if (!tx.getTransactionType().isBalanceIncrement()) {
                    runningConsumedAmount = runningConsumedAmount.subtract(transactionAmount);
                    // Ensure consumed amount doesn't go negative - graceful handling during recomputation
                    if (runningConsumedAmount.compareTo(BigDecimal.ZERO) < 0) {
                        log.warn(
                                "LOC consumed amount would go negative during recomputation. LOC ID: {}, Tx ID: {}, "
                                        + "Current consumed: {}, Transaction amount: {}, Transaction type: {}. "
                                        + "Capping consumed amount at zero.",
                                lineOfCredit.getId(), tx.getId(), runningConsumedAmount.add(transactionAmount), transactionAmount,
                                tx.getTransactionType());
                        // Cap at zero to maintain data integrity
                        runningConsumedAmount = BigDecimal.ZERO;
                        // Adjust available balance to maintain constraint:
                        // available_balance + consumed_amount = effectiveDrawableLimit (creditLimit - blockedAmount)
                        runningAvailableBalance = lineOfCredit.getEffectiveDrawableLimit();
                    }
                }
            }

            // Calculate consumed amount before this transaction
            BigDecimal consumedBefore = runningConsumedAmount;
            if (tx.getTransactionType().isDecrementTransaction() && !tx.getTransactionType().isBalanceDecrement()) {
                // Before disbursement, consumed amount was less
                consumedBefore = runningConsumedAmount.subtract(tx.getAmount());
            } else if (tx.getTransactionType().isIncrementTransaction() && !tx.getTransactionType().isBalanceIncrement()) {
                // Before increment transaction (repayment, reversal, refund, undo, write-off, foreclosure),
                // consumed amount was more
                consumedBefore = runningConsumedAmount.add(tx.getAmount());
            }

            // Extract loanId from reference_number for existing transactions that don't have it set
            if (tx.getLoanId() == null && tx.getReferenceNumber() != null && tx.getReferenceNumber().startsWith("LOAN_")) {
                try {
                    // Extract loan ID from reference_number format: "LOAN_{loanId}_{transactionType}"
                    String[] parts = tx.getReferenceNumber().split("_");
                    if (parts.length >= 2) {
                        Long extractedLoanId = Long.parseLong(parts[1]);
                        tx.setLoanId(extractedLoanId);
                    }
                } catch (NumberFormatException e) {
                    // If parsing fails, leave loanId as null (might be old format or non-loan transaction)
                }
            }

            tx.setBalanceBefore(balanceBefore);
            tx.setBalanceAfter(runningAvailableBalance);
            tx.setConsumedAmountBefore(consumedBefore);
            tx.setConsumedAmountAfter(runningConsumedAmount);

            transactionsToSave.add(tx);
        }

        // 6. Update LOC summary
        lineOfCredit.getSummary().setConsumedAmount(runningConsumedAmount);
        lineOfCredit.getSummary().setAvailableBalance(runningAvailableBalance);
        lineOfCredit.getSummary().setTotalDrawDownCountDerived(totalDrawDownCount);

        // RECEIVABLE: historical ledger amounts may include penalties never reserved at disbursement. Re-anchor
        // final summary to live loan total outstanding, then align the latest recomputed row's after-balances.
        if (lineOfCredit.getProductType() != null && lineOfCredit.getProductType().isReceivable()) {
            reconcileConsumedAmountFromLoanData(lineOfCredit);
            runningConsumedAmount = lineOfCredit.getSummary().getConsumedAmount();
            runningAvailableBalance = lineOfCredit.getSummary().getAvailableBalance();
            if (!transactionsToSave.isEmpty()) {
                LineOfCreditTransaction last = transactionsToSave.get(transactionsToSave.size() - 1);
                last.setBalanceAfter(runningAvailableBalance);
                last.setConsumedAmountAfter(runningConsumedAmount);
            }
        }

        // 7. Save updated transactions (those from startDate onward)
        lineOfCreditTransactionRepository.saveAll(transactionsToSave);
    }

    /**
     * Validates that the current available balance in the system matches the expected balance based on the last
     * transaction record. This helps catch data integrity issues.
     */
    private void validateBalanceConsistency(Long locId, BigDecimal currentSystemBalance,
            Optional<LineOfCreditTransaction> latestTransaction) {
        if (latestTransaction.isPresent()) {
            BigDecimal lastTransactionBalanceAfter = latestTransaction.get().getBalanceAfter();

            // Compare the balances - they should match exactly
            if (currentSystemBalance.compareTo(lastTransactionBalanceAfter) != 0) {
                throw new PlatformApiDataValidationException("error.msg.loc.balance.inconsistency", """
                        Balance inconsistency detected for LOC ID %d.
                        Current system balance: %s, Last transaction balance: %s
                        """.formatted(locId, currentSystemBalance, lastTransactionBalanceAfter), "availableBalance", currentSystemBalance,
                        lastTransactionBalanceAfter);
            }
        }
        // If no transactions exist, no validation is needed as this would be the first transaction
    }

    /**
     * Reconciles consumed_amount by recalculating it from actual loan data under this LOC.
     *
     * <p>
     * Exposure is the FULL commitment against the facility — disbursed <em>and</em> pending — summed per loan:
     * <ul>
     * <li><b>Disbursed &amp; still owing</b> — the amount outstanding: {@code total_outstanding_derived} for RECEIVABLE
     * (P+I+fees/penalties still owed), {@code principal_outstanding_derived} for PAYABLE (LMS-106).</li>
     * <li><b>Submitted (100) / Approved (200) but not yet disbursed</b> — the amount reserved at application
     * ({@code principal_amount_proposed}), so a pending invoice keeps holding the limit even when another loan on the
     * same LOC is repaid.</li>
     * <li><b>Rejected / withdrawn / closed / fully repaid</b> — 0, so an application that never disburses and is then
     * closed releases its hold again.</li>
     * </ul>
     * Counting pending applications is what makes RECEIVABLE behave like PAYABLE's running ledger; previously it summed
     * only disbursed outstanding, which silently dropped a pending reservation on an unrelated repayment.
     * </p>
     *
     * @param lineOfCredit
     *            The line of credit to reconcile (must not be null)
     * @return The recalculated consumed amount based on actual loan data
     * @throws IllegalArgumentException
     *             if lineOfCredit is null
     */
    @Transactional
    public BigDecimal reconcileConsumedAmountFromLoanData(LineOfCredit lineOfCredit) {
        if (lineOfCredit == null) {
            throw new IllegalArgumentException("LineOfCredit cannot be null");
        }

        // Only short-disbursed RECEIVABLE reserves P+I; PAYABLE and full-disbursal receivable types reserve principal
        // only.
        final boolean receivable = lineOfCredit.getProductType() != null && lineOfCredit.getProductType().isReceivable();
        final String outstandingColumn = receivable ? "total_outstanding_derived" : "principal_outstanding_derived";
        // Per-loan exposure against the LOC:
        // * disbursed and still owing -> the amount still outstanding (outstandingColumn);
        // * submitted (100) / approved (200) but NOT yet disbursed -> the amount reserved at application
        // (principal_amount_proposed), so a pending invoice keeps holding the limit even when another loan on the
        // same LOC is repaid;
        // * everything else (rejected / withdrawn / closed / fully repaid) -> 0, so an application that never
        // disburses and is then closed releases its hold again.
        // This makes exposure track the FULL commitment (disbursed + pending) the way PAYABLE's running ledger
        // already does, instead of counting only disbursed loans - which silently dropped a pending reservation the
        // moment an unrelated loan on the same LOC was repaid.
        String sql = """
                SELECT COALESCE(SUM(
                    CASE
                        WHEN COALESCE(l.%s, 0) > 0 THEN l.%s
                        WHEN l.loan_status_id IN (100, 200) THEN COALESCE(l.principal_amount_proposed, l.principal_amount, 0)
                        ELSE 0
                    END), 0)
                FROM m_loan l
                INNER JOIN m_loan_line_of_credit_params mlcp ON mlcp.loan_id = l.id
                WHERE mlcp.line_of_credit_id = ?
                """.formatted(outstandingColumn, outstandingColumn);

        BigDecimal actualConsumedAmount = jdbcTemplate.queryForObject(sql, BigDecimal.class, lineOfCredit.getId());
        if (actualConsumedAmount == null) {
            actualConsumedAmount = BigDecimal.ZERO;
        }

        // Update LOC summary
        // Available Amount = Effective Drawable Limit (Credit Limit - Blocked Amount) - Consumed Amount
        BigDecimal oldConsumedAmount = lineOfCredit.getSummary().getConsumedAmount();

        // Clamp so the row always satisfies the DB check constraints:
        // chk_loc_consumed_amount_non_negative (consumed >= 0),
        // chk_loc_consumed_amount_within_limit (consumed <= maximum_amount),
        // chk_loc_available_balance_non_negative (available >= 0).
        // When the actual outstanding exceeds the maximum/effective limit (e.g. limit decrease, blocked-amount
        // increase, or historical over-disbursement) an unclamped write would push available_balance negative or
        // consumed over the limit, which aborts the entire savings->loan repayment ("Unexpected error updating LOC
        // balance."). We reconcile as close as the invariants allow and log the drift for follow-up.
        final BigDecimal maximumAmount = lineOfCredit.getMaximumAmount();
        final BigDecimal effectiveDrawableLimit = lineOfCredit.getEffectiveDrawableLimit();
        final BigDecimal clampedConsumedAmount = actualConsumedAmount.max(BigDecimal.ZERO).min(maximumAmount);
        final BigDecimal availableBalance = effectiveDrawableLimit.subtract(clampedConsumedAmount).max(BigDecimal.ZERO);

        if (actualConsumedAmount.compareTo(clampedConsumedAmount) != 0
                || effectiveDrawableLimit.subtract(clampedConsumedAmount).signum() < 0) {
            log.warn("""
                    LOC balance reconciliation clamped to satisfy DB constraints.
                    LOC ID: {}, Product type: {}, Maximum amount: {}, Effective drawable limit: {},
                    Raw consumed (sum {}): {}, Clamped consumed: {}, Available balance: {}.
                    This indicates outstanding exceeds the LOC limit - please review the LOC/loan data.
                    """, lineOfCredit.getId(), lineOfCredit.getProductType(), maximumAmount, effectiveDrawableLimit, outstandingColumn,
                    actualConsumedAmount, clampedConsumedAmount, availableBalance);
        }

        lineOfCredit.getSummary().setConsumedAmount(clampedConsumedAmount);
        lineOfCredit.getSummary().setAvailableBalance(availableBalance);

        if (oldConsumedAmount.compareTo(clampedConsumedAmount) != 0) {
            log.info("Reconciled LOC consumed from loan outstanding. LOC ID: {}, productType: {}, column: {}, old: {}, new: {}",
                    lineOfCredit.getId(), lineOfCredit.getProductType(), outstandingColumn, oldConsumedAmount, clampedConsumedAmount);
        }

        return clampedConsumedAmount;
    }

    /**
     * RECEIVABLE loan-linked repayment paths must re-anchor consumed to loan total outstanding so penalty/residual
     * repayments cannot drift the available limit.
     *
     * <p>
     * Crucially this must NOT run on the DISBURSEMENT (drawdown-creation) path. A new drawdown is recorded at loan
     * submission time, when the loan has not been disbursed yet and its {@code total_outstanding_derived} is still 0.
     * Re-anchoring to SUM(outstanding) at that instant wipes the amount we just reserved, leaving consumed_amount = 0
     * and the LOC utilisation showing no change (the drawdown-does-not-reduce-limit bug). On disbursement we therefore
     * keep the straight reservation ({@code consumed += drawdown amount}); reconciliation to true outstanding happens
     * later on the first repayment/increment event, by which point the outstanding columns are populated.
     * </p>
     *
     * <p>
     * Limit INCREMENT/DECREMENT/BLOCK/UNBLOCK (no loanId) are left untouched.
     * </p>
     */
    private static boolean shouldReconcileReceivableExposure(LineOfCredit lineOfCredit, Long loanId, LineOfCreditTransactionType type) {
        return loanId != null && lineOfCredit.getProductType() != null && lineOfCredit.getProductType().isReceivable() && type != null
                && type.isIncrementTransaction();
    }

}
