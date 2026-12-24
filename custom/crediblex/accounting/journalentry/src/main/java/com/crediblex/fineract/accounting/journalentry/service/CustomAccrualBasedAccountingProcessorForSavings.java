package com.crediblex.fineract.accounting.journalentry.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.closure.domain.GLClosure;
import org.apache.fineract.accounting.common.AccountingConstants.AccrualAccountsForSavings;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.SavingsDTO;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.AccrualBasedAccountingProcessorForSavings;
import org.apache.fineract.organisation.office.domain.Office;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Custom Accrual-Based Accounting Processor for Savings
 *
 * Hardcoded RBF logic: For RBF savings products, uses GL 200040 instead of LIABILITY_TRANSFER when loan is disbursed to
 * savings.
 *
 * Hardcoded LOC Receivable logic: For LOC Receivable products, skips journal entries for account transfers (handled on
 * loan side) and creates custom entries for normal deposits (DR 100062, CR 200080).
 */
@Slf4j
@Primary
@Component
public class CustomAccrualBasedAccountingProcessorForSavings extends AccrualBasedAccountingProcessorForSavings {

    // LOC Activation Processing Fee GL Codes
    private static final String LOC_ACTIVATION_DEBIT_GL_CODE = "100062"; // Client Receivable Clearing Acc - Current
                                                                         // Asset
    private static final String LOC_ACTIVATION_FEE_INCOME_GL_CODE = "300004"; // Loan Servicing / Processing Fee Income
                                                                              // - Revenue
    private static final String LOC_ACTIVATION_VAT_GL_CODE = "200065"; // Value Added Tax - VAT - Current Liability

    private final AccountingProcessorHelper helper;
    private final GLAccountRepository glAccountRepository;
    private final JdbcTemplate jdbcTemplate;
    private final LOCAccountingHelper locAccountingHelper;

    @Autowired
    public CustomAccrualBasedAccountingProcessorForSavings(AccountingProcessorHelper accountingProcessorHelper,
            GLAccountRepository glAccountRepository, JdbcTemplate jdbcTemplate, LOCAccountingHelper locAccountingHelper) {
        super(accountingProcessorHelper);
        this.helper = accountingProcessorHelper;
        this.glAccountRepository = glAccountRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.locAccountingHelper = locAccountingHelper;
    }

    @Override
    public void createJournalEntriesForSavings(final SavingsDTO savingsDTO) {
        final GLClosure latestGLClosure = this.helper.getLatestClosureByBranch(savingsDTO.getOfficeId());
        final Long savingsProductId = savingsDTO.getSavingsProductId();
        final Long savingsId = savingsDTO.getSavingsId();
        final String currencyCode = savingsDTO.getCurrencyCode();

        // Track transactions that were processed by custom logic to avoid duplicate processing
        java.util.List<Integer> processedTransactionIndices = new java.util.ArrayList<>();

        for (int i = 0; i < savingsDTO.getNewSavingsTransactions().size(); i++) {
            final SavingsTransactionDTO savingsTransactionDTO = savingsDTO.getNewSavingsTransactions().get(i);
            final LocalDate transactionDate = savingsTransactionDTO.getTransactionDate();
            final String transactionId = savingsTransactionDTO.getTransactionId();
            final Office office = this.helper.getOfficeById(savingsTransactionDTO.getOfficeId());
            final Long paymentTypeId = savingsTransactionDTO.getPaymentTypeId();
            final boolean isReversal = savingsTransactionDTO.isReversed();
            final BigDecimal amount = savingsTransactionDTO.getAmount();

            this.helper.checkForBranchClosures(latestGLClosure, transactionDate);

            // Custom logic: Handle RBF and LOC Receivable deposits/withdrawals with account transfer
            // For RBF and LOC Receivable products: DO NOT create any journal entries on savings side
            // Journal entries will only be created on the loan side
            if (savingsTransactionDTO.getTransactionType().isDeposit() && savingsTransactionDTO.isAccountTransfer()) {
                // Check if the linked loan product is RBF or LOC Receivable (not the savings product)
                Long linkedLoanProductId = getLinkedLoanProductId(savingsId);
                if (locAccountingHelper.isFactoringLocSavingsAccount(savingsId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: Factoring LOC detected - Skipping journal entries for deposit (loan disbursement)");
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isRBFLoanProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: RBF loan product detected - Skipping journal entries for deposit (loan disbursement)");
                    // Skip journal entry creation for RBF deposits
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isLOCReceivableLoanProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Receivable loan product detected - Skipping journal entries for deposit (loan disbursement)");
                    // Skip journal entry creation for LOC Receivable deposits - handled on loan side
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isPayableLOCProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Payable loan product detected - Skipping journal entries for deposit (loan disbursement)");
                    // Skip journal entry creation for LOC Payable deposits - handled on loan side
                    processedTransactionIndices.add(i);
                    continue;
                }
                // Non-RBF/Non-LOC Receivable: Use default parent logic - mark for later processing
                processedTransactionIndices.add(i);
            }
            // Custom logic: Handle RBF and LOC Receivable withdrawals with account transfer (loan repayment from
            // savings)
            else if (savingsTransactionDTO.getTransactionType().isWithdrawal() && savingsTransactionDTO.isAccountTransfer()) {
                // Check if the linked loan product is RBF or LOC Receivable (not the savings product)
                Long linkedLoanProductId = getLinkedLoanProductId(savingsId);
                if (locAccountingHelper.isFactoringLocSavingsAccount(savingsId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: Factoring LOC detected - Skipping journal entries for withdrawal (loan repayment)");
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isRBFLoanProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: RBF loan product detected - Skipping journal entries for withdrawal (loan repayment)");
                    // Skip journal entry creation for RBF withdrawals
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isLOCReceivableLoanProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Receivable loan product detected - Skipping journal entries for withdrawal (loan repayment)");
                    // Skip journal entry creation for LOC Receivable withdrawals - handled on loan side
                    processedTransactionIndices.add(i);
                    continue;
                }
                if (linkedLoanProductId != null && locAccountingHelper.isPayableLOCProduct(linkedLoanProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Payable loan product detected - Skipping journal entries for withdrawal (loan repayment)");
                    // Skip journal entry creation for LOC Payable withdrawals - handled on loan side
                    processedTransactionIndices.add(i);
                    continue;
                }
                // Non-RBF/Non-LOC Receivable: Use default parent logic - mark for later processing
                processedTransactionIndices.add(i);
            } else if (savingsTransactionDTO.getTransactionType().isDeposit() && !savingsTransactionDTO.isAccountTransfer()) {
                // Normal deposits (not account transfers)

                // Factoring settlement can be the LAA activation account. Post Factoring cash-margin and
                // repayment deposits before the LAA skip, otherwise sheet entries never reach the ledger.
                if (locAccountingHelper.isFactoringLocSavingsAccount(savingsId)
                        || (locAccountingHelper.isCashMarginPaymentType(paymentTypeId)
                                && locAccountingHelper.isFactoringOnlyClientCashMarginAccount(savingsId))) {
                    postFactoringDeposit(office, currencyCode, savingsId, transactionId, transactionDate, amount, paymentTypeId,
                            isReversal);
                    processedTransactionIndices.add(i);
                    continue;
                }

                // LOC Activation: Skip journal entries entirely - handled elsewhere
                if (savingsProductId != null && locAccountingHelper.isLOCActivationSavingsProduct(savingsProductId)) {
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Activation savings product detected - Skipping journal entries for normal deposit");
                    processedTransactionIndices.add(i);
                    continue;
                }

                // For RBF savings product, if payment_type = 5 (RBF Loan Disbursement), ignore it and use default GL
                // 100062
                if (paymentTypeId != null && paymentTypeId == 5L) {
                    // Payment type 5 is for loan disbursements, not normal deposits
                    // Use NULL to get the default ASSET account (100062) instead of 100003
                    log.debug(
                            "CustomAccrualBasedAccountingProcessorForSavings: Normal deposit with payment_type=5, using default GL (100062) instead");
                    // Create journal entries with payment_type = null to get default GL 100062
                    // For deposits: DR ASSET (1), CR SAVINGS_CONTROL (2)
                    this.helper.createCashBasedJournalEntriesAndReversalsForSavings(office, currencyCode,
                            AccrualAccountsForSavings.SAVINGS_REFERENCE.getValue(), AccrualAccountsForSavings.SAVINGS_CONTROL.getValue(),
                            savingsProductId, null, savingsId, transactionId, transactionDate, amount, isReversal);
                } else {
                    // Use default parent logic
                    super.createJournalEntriesForSavings(savingsDTO);
                }
                // Normal deposits (not account transfers) - use default parent logic
                // Note: Payment type 5 (RBF Loan Disbursement) is only used for account transfers (disbursements)
                // and withdrawals (repayments), so it won't appear in normal deposits
                processedTransactionIndices.add(i);
            } else if (savingsTransactionDTO.getTransactionType().isWithdrawal() && !savingsTransactionDTO.isAccountTransfer()
                    && paymentTypeId != null && locAccountingHelper.isRBFLoanDisbursementPaymentType(paymentTypeId)) {
                // RBF Manual withdrawal (payment type identified by code_name RBF_LOAN_DISBURSEMENT)
                Long linkedLoanProductId = getLinkedLoanProductId(savingsId);
                if (linkedLoanProductId != null && locAccountingHelper.isRBFLoanProduct(linkedLoanProductId)) {
                    // RBF Loan Repayment withdrawal: DR 200040 (RBF Loan Payable), CR 100003 (Bank)
                    log.info("CustomAccrualBasedAccountingProcessorForSavings: RBF manual withdrawal - DR 200040, CR Bank");
                    GLAccount rbfGLAccount = locAccountingHelper.getRBFGLAccount();
                    GLAccount bankAccount = getLinkedGLAccountForSavingsProduct(savingsProductId,
                            AccrualAccountsForSavings.SAVINGS_REFERENCE.getValue(), paymentTypeId);
                    if (rbfGLAccount != null && bankAccount != null) {
                        this.helper.createDebitJournalEntryForSavings(office, currencyCode, rbfGLAccount, savingsId, transactionId,
                                transactionDate, amount);
                        this.helper.createCreditJournalEntryForSavings(office, currencyCode, bankAccount, savingsId, transactionId,
                                transactionDate, amount);
                        processedTransactionIndices.add(i);
                    } else {
                        log.error("RBF GL Account 200040 or Bank Account not found, using default logic for this transaction");
                        // Do NOT mark as processed - let parent handle it
                    }
                } else {
                    // Not RBF product but has payment_type=5, use default logic
                    // Do NOT mark as processed - let parent handle it
                }
            } else if (savingsTransactionDTO.getTransactionType().isWithdrawal() && !savingsTransactionDTO.isAccountTransfer()
                    && paymentTypeId != null && locAccountingHelper.isPayableLOCDisbursementPaymentType(paymentTypeId)) {
                // LOC Manual withdrawal (payment type identified by code_name DISBURSEMENT_OF_INVOICE, or
                // PAYABLES_DISBURSEMENT for LOC Payable)
                Long linkedLoanProductId = getLinkedLoanProductId(savingsId);
                if (locAccountingHelper.isFactoringLocSavingsAccount(savingsId)) {
                    // Factoring reuses the receivable loan product. Keep this withdrawal on the Factoring path.
                    if (locAccountingHelper.isDisbursementOfInvoicePaymentType(paymentTypeId)) {
                        log.info("CustomAccrualBasedAccountingProcessorForSavings: Factoring LOC manual withdrawal - DR 200044, CR 100003");
                        GLAccount locLoanPayableAccount = locAccountingHelper.getFactoringPayableGLAccount();
                        GLAccount bankAccount = locAccountingHelper.getFactoringDisbursementBankGLAccount();
                        if (locLoanPayableAccount != null && bankAccount != null) {
                            postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount,
                                    locLoanPayableAccount, bankAccount, isReversal);
                            processedTransactionIndices.add(i);
                        } else {
                            log.error("Factoring GL Account 200044 or 100003 not found, using default logic for this transaction");
                        }
                    }
                } else if (linkedLoanProductId != null && locAccountingHelper.isLOCReceivableLoanProduct(linkedLoanProductId)
                        && locAccountingHelper.isDisbursementOfInvoicePaymentType(paymentTypeId)) {
                    // LOC Receivable Loan Repayment withdrawal: DR 200041 (Loan Payable - Invoice Discounting), CR
                    // 100003 (Bank)
                    log.info("CustomAccrualBasedAccountingProcessorForSavings: LOC Receivable manual withdrawal - DR 200041, CR Bank");
                    GLAccount locLoanPayableAccount = locAccountingHelper.getReceivableLOCGLAccount();
                    GLAccount bankAccount = getLinkedGLAccountForSavingsProduct(savingsProductId,
                            AccrualAccountsForSavings.SAVINGS_REFERENCE.getValue(), paymentTypeId);
                    if (locLoanPayableAccount != null && bankAccount != null) {
                        this.helper.createDebitJournalEntryForSavings(office, currencyCode, locLoanPayableAccount, savingsId, transactionId,
                                transactionDate, amount);
                        this.helper.createCreditJournalEntryForSavings(office, currencyCode, bankAccount, savingsId, transactionId,
                                transactionDate, amount);
                        processedTransactionIndices.add(i);
                    } else {
                        log.error("LOC Receivable GL Account 200041 or Bank Account not found, using default logic for this transaction");
                        // Do NOT mark as processed - let parent handle it
                    }
                } else if (linkedLoanProductId != null && locAccountingHelper.isPayableLOCProduct(linkedLoanProductId)) {
                    // LOC Payable Loan Repayment withdrawal: DR 200042 (Loan Payable - Payable LOC), CR
                    // 100003 (Bank)
                    log.info("CustomAccrualBasedAccountingProcessorForSavings: LOC Payable manual withdrawal - DR 200042, CR Bank");
                    GLAccount locPayableLoanPayableAccount = locAccountingHelper.getPayableLOCGLAccount();
                    GLAccount bankAccount = getLinkedGLAccountForSavingsProduct(savingsProductId,
                            AccrualAccountsForSavings.SAVINGS_REFERENCE.getValue(), paymentTypeId);
                    if (locPayableLoanPayableAccount != null && bankAccount != null) {
                        this.helper.createDebitJournalEntryForSavings(office, currencyCode, locPayableLoanPayableAccount, savingsId,
                                transactionId, transactionDate, amount);
                        this.helper.createCreditJournalEntryForSavings(office, currencyCode, bankAccount, savingsId, transactionId,
                                transactionDate, amount);
                        processedTransactionIndices.add(i);
                    } else {
                        log.error("LOC Payable GL Account 200042 or Bank Account not found, using default logic for this transaction");
                        // Do NOT mark as processed - let parent handle it
                    }
                } else {
                    // Not LOC Receivable product but has payment_type=73, use default logic
                    // Do NOT mark as processed - let parent handle it
                }
            } else if (savingsTransactionDTO.getTransactionType().isWithdrawal() && !savingsTransactionDTO.isAccountTransfer()
                    && locAccountingHelper.isFactoringLocSavingsAccount(savingsId)
                    && (paymentTypeId == null || !locAccountingHelper.isDisbursementOfInvoicePaymentType(paymentTypeId))) {
                log.info(
                        "CustomAccrualBasedAccountingProcessorForSavings: Factoring LOC refund withdrawal - DR 200080, CR 100062, DR 100062, CR 100001");
                GLAccount locClearingAccount = locAccountingHelper.getFactoringClearingGLAccount();
                GLAccount clientReceivableAccount = locAccountingHelper.getLOCReceivableDebitGLAccount();
                GLAccount bankAccount = locAccountingHelper.getFactoringRepaymentBankGLAccount();
                if (locClearingAccount != null && clientReceivableAccount != null && bankAccount != null) {
                    postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount, locClearingAccount,
                            clientReceivableAccount, isReversal);
                    postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount,
                            clientReceivableAccount, bankAccount, isReversal);
                    processedTransactionIndices.add(i);
                } else {
                    log.error("Factoring GL Accounts (200080, 100062 or 100001) not found, using default logic for this transaction");
                }
            } else if (savingsTransactionDTO.getTransactionType().isWithdrawal() && !savingsTransactionDTO.isAccountTransfer()
                    && paymentTypeId != null && locAccountingHelper.isProcessingFeePaymentType(paymentTypeId)) {
                // LOC Activation Processing Fee withdrawal (payment type identified by code_name PROCESSING_FEE)
                Long linkedLoanProductId = getLinkedLoanProductId(savingsId);
                if (linkedLoanProductId == null && locAccountingHelper.isLOCActivationSavingsProduct(savingsProductId)) {
                    // LOC Activation Processing Fee withdrawal:
                    // DR 100062 (Client Receivable Clearing Acc - Current Asset) - Total amount
                    // CR 300004 (Loan Servicing / Processing Fee Income - Revenue) - Fee amount (excluding VAT)
                    // CR 200065 (Value Added Tax - VAT - Current Liability) - VAT amount
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForSavings: LOC Activation processing fee withdrawal - DR 100062, CR 300004, CR 200065");

                    GLAccount debitAccount = glAccountRepository.findOneByGlCode(LOC_ACTIVATION_DEBIT_GL_CODE).orElse(null);
                    GLAccount feeIncomeAccount = glAccountRepository.findOneByGlCode(LOC_ACTIVATION_FEE_INCOME_GL_CODE).orElse(null);
                    GLAccount vatAccount = glAccountRepository.findOneByGlCode(LOC_ACTIVATION_VAT_GL_CODE).orElse(null);

                    if (debitAccount != null && feeIncomeAccount != null && vatAccount != null) {
                        // Get the tax/VAT amount from the LOC charge linked to this savings account
                        // The LOC charge has the actual tax amount configured (not hardcoded 5%)
                        BigDecimal vatAmount = BigDecimal.ZERO;
                        BigDecimal feeAmount = amount;

                        // First, try to get VAT from taxPayments in the SavingsTransactionDTO
                        java.util.List<org.apache.fineract.accounting.journalentry.data.TaxPaymentDTO> taxPaymentsList = savingsTransactionDTO
                                .getTaxPayments();
                        if (taxPaymentsList != null && !taxPaymentsList.isEmpty()) {
                            for (org.apache.fineract.accounting.journalentry.data.TaxPaymentDTO taxPayment : taxPaymentsList) {
                                if (taxPayment.getAmount() != null && taxPayment.getAmount().compareTo(BigDecimal.ZERO) > 0) {
                                    vatAmount = vatAmount.add(taxPayment.getAmount());
                                }
                            }
                            if (vatAmount.compareTo(BigDecimal.ZERO) > 0) {
                                feeAmount = amount.subtract(vatAmount);
                                log.info("CustomAccrualBasedAccountingProcessorForSavings: Got VAT {} from taxPayments, fee amount = {}",
                                        vatAmount, feeAmount);
                            }
                        }

                        // Fallback 1: Query the LOC charges directly using the settlement savings account ID
                        // This is more reliable than querying through the paid_by table (similar to LOC API approach)
                        if (vatAmount.compareTo(BigDecimal.ZERO) == 0) {
                            vatAmount = locAccountingHelper.getLOCChargeTaxAmountBySavingsAccount(savingsId);
                            if (vatAmount.compareTo(BigDecimal.ZERO) > 0) {
                                feeAmount = amount.subtract(vatAmount);
                                log.info(
                                        "CustomAccrualBasedAccountingProcessorForSavings: Got VAT {} from LOC charges (by savings account), fee amount = {}",
                                        vatAmount, feeAmount);
                            }
                        }

                        // Fallback 2: Query the LOC charge via paid_by link table (legacy approach)
                        if (vatAmount.compareTo(BigDecimal.ZERO) == 0) {
                            vatAmount = locAccountingHelper.getLOCChargeTaxAmount(transactionId);
                            if (vatAmount.compareTo(BigDecimal.ZERO) > 0) {
                                feeAmount = amount.subtract(vatAmount);
                                log.info(
                                        "CustomAccrualBasedAccountingProcessorForSavings: Got VAT {} from LOC charge (by transaction), fee amount = {}",
                                        vatAmount, feeAmount);
                            }
                        }

                        // If still no VAT found, the charge might not have tax configured - use full amount as fee
                        if (vatAmount.compareTo(BigDecimal.ZERO) == 0) {
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForSavings: No VAT found for LOC Activation, using full amount {} as fee",
                                    amount);
                            feeAmount = amount;
                        }

                        if (isReversal) {
                            // Reversal: Swap DR/CR
                            this.helper.createCreditJournalEntryForSavings(office, currencyCode, debitAccount, savingsId, transactionId,
                                    transactionDate, amount);
                            this.helper.createDebitJournalEntryForSavings(office, currencyCode, feeIncomeAccount, savingsId, transactionId,
                                    transactionDate, feeAmount);
                            if (vatAmount.compareTo(BigDecimal.ZERO) > 0) {
                                this.helper.createDebitJournalEntryForSavings(office, currencyCode, vatAccount, savingsId, transactionId,
                                        transactionDate, vatAmount);
                            }
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForSavings: LOC Activation processing fee REVERSAL - CR 100062 {}, DR 300004 {}, DR 200065 {}",
                                    amount, feeAmount, vatAmount);
                        } else {
                            // Normal: DR 100062 (total), CR 300004 (fee), CR 200065 (VAT)
                            this.helper.createDebitJournalEntryForSavings(office, currencyCode, debitAccount, savingsId, transactionId,
                                    transactionDate, amount);
                            this.helper.createCreditJournalEntryForSavings(office, currencyCode, feeIncomeAccount, savingsId, transactionId,
                                    transactionDate, feeAmount);
                            if (vatAmount.compareTo(BigDecimal.ZERO) > 0) {
                                this.helper.createCreditJournalEntryForSavings(office, currencyCode, vatAccount, savingsId, transactionId,
                                        transactionDate, vatAmount);
                            }
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForSavings: LOC Activation processing fee - DR 100062 {}, CR 300004 {}, CR 200065 {}",
                                    amount, feeAmount, vatAmount);
                        }
                        processedTransactionIndices.add(i);
                    } else {
                        log.error(
                                "LOC Activation GL Accounts (100062, 300004, or 200065) not found, using default logic for this transaction");
                        // Do NOT mark as processed - let parent handle it
                    }
                } else {
                    // Not LOC Activation product but has payment_type=1, use default logic
                    // Do NOT mark as processed - let parent handle it
                }
            }
            // For all other transaction types that were not explicitly handled, they will be processed by parent below
        }

        // IMPORTANT: Only delegate to parent for transactions that were NOT processed by custom logic
        // This prevents duplicate GL entries for handled transaction types
        if (processedTransactionIndices.size() < savingsDTO.getNewSavingsTransactions().size()) {
            // Create a filtered list with only unprocessed transactions
            java.util.List<SavingsTransactionDTO> unprocessedTransactions = new java.util.ArrayList<>();
            for (int i = 0; i < savingsDTO.getNewSavingsTransactions().size(); i++) {
                if (!processedTransactionIndices.contains(i)) {
                    unprocessedTransactions.add(savingsDTO.getNewSavingsTransactions().get(i));
                }
            }

            if (!unprocessedTransactions.isEmpty()) {
                log.debug(
                        "CustomAccrualBasedAccountingProcessorForSavings: {} transactions were handled by custom logic, delegating {} unprocessed transactions to parent processor",
                        processedTransactionIndices.size(), unprocessedTransactions.size());

                // Call parent's processing logic for handled transactions that use default logic
                for (int i = 0; i < savingsDTO.getNewSavingsTransactions().size(); i++) {
                    if (processedTransactionIndices.contains(i)) {
                        SavingsTransactionDTO tx = savingsDTO.getNewSavingsTransactions().get(i);
                        if ((tx.getTransactionType().isDeposit() && tx.isAccountTransfer())
                                || (tx.getTransactionType().isWithdrawal() && tx.isAccountTransfer())
                                || (tx.getTransactionType().isDeposit() && !tx.isAccountTransfer())) {
                            // These need parent logic
                            unprocessedTransactions.add(tx);
                        }
                    }
                }
            }

            if (!unprocessedTransactions.isEmpty()) {
                super.createJournalEntriesForSavings(savingsDTO);
            }
        }
    }

    /**
     * Get the linked loan product ID from the savings account When a loan is disbursed to savings, the savings account
     * is linked to a loan account
     */
    private Long getLinkedLoanProductId(Long savingsId) {
        if (savingsId == null) {
            return null;
        }

        try {
            // Query the linked loan product from m_portfolio_account_associations
            // When loan is linked to savings: loan_account_id = loan ID, linked_savings_account_id = savings ID
            String sql = "SELECT la.product_id FROM m_portfolio_account_associations paa "
                    + "JOIN m_loan la ON la.id = paa.loan_account_id "
                    + "WHERE paa.linked_savings_account_id = ? AND paa.association_type_enum = 1 AND paa.is_active = true LIMIT 1";
            Long loanProductId = jdbcTemplate.queryForObject(sql, Long.class, savingsId);
            log.info("CustomAccrualBasedAccountingProcessorForSavings: Found linked loan product {} for savingsId {}", loanProductId,
                    savingsId);
            return loanProductId;
        } catch (Exception e) {
            log.warn("CustomAccrualBasedAccountingProcessorForSavings: Error finding linked loan product for savingsId {}: {}", savingsId,
                    e.getMessage());
            return null;
        }
    }

    /**
     * Get SAVINGS_CONTROL account for the savings product
     */
    private GLAccount getSavingsControlAccount(Long savingsProductId, Long paymentTypeId) {
        try {
            // Query the ProductToGLAccountMapping directly
            // Note: Column name is 'payment_type', not 'payment_type_id'
            Long glAccountId = null;

            // Try with payment type first (if provided)
            if (paymentTypeId != null) {
                String sql = "SELECT gl_account_id FROM acc_product_mapping WHERE product_id = ? AND product_type = ? AND financial_account_type = ? AND payment_type = ? LIMIT 1";
                try {
                    glAccountId = jdbcTemplate.queryForObject(sql, Long.class, savingsProductId, 2, // SAVING product
                                                                                                    // type
                            AccrualAccountsForSavings.SAVINGS_CONTROL.getValue(), paymentTypeId);
                } catch (Exception e) {
                    log.debug("No mapping found with payment type {}, will try without: {}", paymentTypeId, e.getMessage());
                }
            }

            // If not found with payment type, try without payment type (payment_type IS NULL)
            if (glAccountId == null) {
                String sql = "SELECT gl_account_id FROM acc_product_mapping WHERE product_id = ? AND product_type = ? AND financial_account_type = ? AND payment_type IS NULL LIMIT 1";
                glAccountId = jdbcTemplate.queryForObject(sql, Long.class, savingsProductId, 2,
                        AccrualAccountsForSavings.SAVINGS_CONTROL.getValue());
            }

            if (glAccountId != null) {
                return glAccountRepository.findById(glAccountId).orElse(null);
            }
            return null;
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn("CustomAccrualBasedAccountingProcessorForSavings: Error finding SAVINGS_CONTROL account: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Get linked GL account for savings product
     */
    private GLAccount getLinkedGLAccountForSavingsProduct(Long savingsProductId, int accountMappingTypeId, Long paymentTypeId) {
        try {
            Long glAccountId = null;
            if (paymentTypeId != null) {
                String sql = "SELECT gl_account_id FROM acc_product_mapping WHERE product_id = ? AND product_type = ? AND financial_account_type = ? AND payment_type = ? LIMIT 1";
                try {
                    glAccountId = jdbcTemplate.queryForObject(sql, Long.class, savingsProductId, 2, accountMappingTypeId, paymentTypeId);
                } catch (Exception e) {
                    log.debug("No mapping found with payment type, will try without");
                }
            }
            if (glAccountId == null) {
                String sql = "SELECT gl_account_id FROM acc_product_mapping WHERE product_id = ? AND product_type = ? AND financial_account_type = ? AND payment_type IS NULL LIMIT 1";
                glAccountId = jdbcTemplate.queryForObject(sql, Long.class, savingsProductId, 2, accountMappingTypeId);
            }
            if (glAccountId != null) {
                return glAccountRepository.findById(glAccountId).orElse(null);
            }
            return null;
        } catch (Exception e) {
            log.error("Error finding GL account for savings product: {}", e.getMessage());
            return null;
        }
    }

    private boolean postFactoringDeposit(Office office, String currencyCode, Long savingsId, String transactionId,
            LocalDate transactionDate, BigDecimal amount, Long paymentTypeId, boolean isReversal) {
        if (locAccountingHelper.isCashMarginPaymentType(paymentTypeId)) {
            log.info(
                    "CustomAccrualBasedAccountingProcessorForSavings: Factoring cash margin deposit - DR 100004, CR 100062, DR 100062, CR 210005");
            GLAccount bankAccount = locAccountingHelper.getFactoringCashMarginBankGLAccount();
            GLAccount clearingAccount = locAccountingHelper.getLOCReceivableDebitGLAccount();
            GLAccount cashMarginAccount = locAccountingHelper.getFactoringCashMarginGLAccount();
            if (bankAccount == null || clearingAccount == null || cashMarginAccount == null) {
                log.error("Factoring cash margin GL Accounts (100004, 100062 or 210005) not found");
                return false;
            }
            postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount, bankAccount, clearingAccount,
                    isReversal);
            postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount, clearingAccount,
                    cashMarginAccount, isReversal);
            return true;
        }
        log.info(
                "CustomAccrualBasedAccountingProcessorForSavings: Factoring LOC repayment deposit - DR 100001, CR 100062, DR 100062, CR 200080");
        GLAccount bankAccount = locAccountingHelper.getFactoringRepaymentBankGLAccount();
        GLAccount clearingAccount = locAccountingHelper.getLOCReceivableDebitGLAccount();
        GLAccount locClearingAccount = locAccountingHelper.getFactoringClearingGLAccount();
        if (bankAccount == null || clearingAccount == null || locClearingAccount == null) {
            log.error("Factoring GL Accounts (100001, 100062 or 200080) not found");
            return false;
        }
        postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount, bankAccount, clearingAccount,
                isReversal);
        postFactoringSavingsPair(office, currencyCode, savingsId, transactionId, transactionDate, amount, clearingAccount,
                locClearingAccount, isReversal);
        return true;
    }

    private void postFactoringSavingsPair(Office office, String currencyCode, Long savingsId, String transactionId,
            LocalDate transactionDate, BigDecimal amount, GLAccount debitAccount, GLAccount creditAccount, boolean isReversal) {
        if (isReversal) {
            this.helper.createDebitJournalEntryForSavings(office, currencyCode, creditAccount, savingsId, transactionId, transactionDate,
                    amount);
            this.helper.createCreditJournalEntryForSavings(office, currencyCode, debitAccount, savingsId, transactionId, transactionDate,
                    amount);
            return;
        }
        this.helper.createDebitJournalEntryForSavings(office, currencyCode, debitAccount, savingsId, transactionId, transactionDate,
                amount);
        this.helper.createCreditJournalEntryForSavings(office, currencyCode, creditAccount, savingsId, transactionId, transactionDate,
                amount);
    }
}
