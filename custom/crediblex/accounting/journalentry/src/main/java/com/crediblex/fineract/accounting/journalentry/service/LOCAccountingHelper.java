/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package com.crediblex.fineract.accounting.journalentry.service;

import com.crediblex.fineract.portfolio.loanaccount.util.SavingsToSavingsTransferContext;
import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Shared utility class for LOC (Line of Credit) accounting operations. Contains common methods used by both
 * CustomCashBasedAccountingProcessorForSavings and CustomAccrualBasedAccountingProcessorForSavings.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LOCAccountingHelper {

    // LOC Product Short Names
    public static final String LOC_ACTIVATION_PRODUCT_SHORT_NAME = "LAA";
    public static final String RBF_PRODUCT_SHORT_NAME = "RBF";
    public static final String FALLBACK_SAVINGS_PRODUCT_SHORT_NAME = "FBSA";
    public static final String CASH_MARGIN_PRODUCT_SHORT_NAME = "CMSA";

    // LOC Product External IDs
    public static final String LOC_RECEIVABLE_PRODUCT_EXTERNAL_ID = "LOC_INVOICE_DISCOUNTING";
    public static final String PAYABLE_LOC_PRODUCT_EXTERNAL_ID = "LOC_PAYABLE_FINANCING";

    // m_line_of_credit.product_type value (LocProductType name) for Receivable Non-Recourse LOCs
    public static final String RECEIVABLE_NON_RECOURSE_LOC_PRODUCT_TYPE = "RECEIVABLE_NON_RECOURSE";

    // Payment Type Code Names (from m_payment_type.code_name)
    public static final String DISBURSEMENT_OF_INVOICE_CODE_NAME = "DISBURSEMENT_OF_INVOICE";
    public static final String PAYABLES_DISBURSEMENT_CODE_NAME = "PAYABLES_DISBURSEMENT";
    public static final String RBF_LOAN_DISBURSEMENT_CODE_NAME = "RBF_LOAN_DISBURSEMENT";
    public static final String PROCESSING_FEE_CODE_NAME = "PROCESSING_FEE";

    // GL Codes
    public static final String LOC_ACTIVATION_DEBIT_GL_CODE = "100062";
    public static final String LOC_ACTIVATION_FEE_INCOME_GL_CODE = "300004";
    public static final String LOC_ACTIVATION_VAT_GL_CODE = "200065";
    public static final String LOC_RECEIVABLE_DEBIT_GL_CODE = "100062";
    public static final String LOC_RECEIVABLE_CREDIT_GL_CODE = "200080";
    public static final String LOC_PAYABLE_DEBIT_GL_CODE = "100062";
    public static final String LOC_PAYABLE_CREDIT_GL_CODE = "200080";
    public static final String LOC_PAYABLE_EARLY_CLOSURE_GL_CODE = "200080"; // Same as LOC_PAYABLE_CREDIT_GL_CODE -
                                                                             // used for early/foreclosure closure debit
    public static final String LOC_PAYABLE_NORMAL_CLOSURE_GL_CODE = "200080"; // Used for normal closure (regular EMI)
                                                                              // debit
    public static final String LOC_LPI_INCOME_GL_CODE = "300017"; // Over Due Interest - LPI - Payable Financing
    public static final String LOC_RECEIVABLE_LPI_INCOME_GL_CODE = "300014"; // Over Due Interest - LPI - Invoice
                                                                             // Discounting
    // Over Due Interest Charge Receivable
    public static final String OVERDUE_INTEREST_RECEIVABLE_GL_CODE = "100030";
    // Interest Income - Invoice Discounting - Receivable. Finance's Invoice Financing sheet credits this account;
    // the product mapping for interest income is a different GL, so Invoice Financing looks this code up directly.
    public static final String INVOICE_FINANCING_INTEREST_INCOME_GL_CODE = "300008";
    public static final String LOC_RECEIVABLE_LOAN_PAYABLE_GL_CODE = "200041";
    public static final String LOC_RECEIVABLE_UNEARNED_INTEREST_REFUND_GL_CODE = "100001";
    public static final String LOC_RECEIVABLE_DEFERRED_INTEREST_GL_CODE = "200084";
    // Journal entry transaction id suffix for the foreclosure refund group (e.g. L117416-R)
    public static final String FORECLOSURE_REFUND_TRANSACTION_SUFFIX = "-R";
    public static final String RBF_GL_CODE = "200040";
    public static final String PAYABLE_LOC_GL_CODE = "200042"; // Loan Payable - Payable LOC
    public static final String FACTOR_RATE_PAYABLE_GL_CODE = "200043"; // Loan Payable - POS Revenue Based Financing
    public static final String FACTOR_RATE_DEFERRED_FEE_GL_CODE = "200084"; // Deferred Processing fee revenue
    public static final String FACTOR_RATE_CLEARING_GL_CODE = "200085"; // Factor Rate / POS - Clearing
    public static final String FACTOR_RATE_FEE_INCOME_GL_CODE = "300012"; // Processing Fee Income - POS Revenue Based
                                                                          // Financing
    public static final String FACTOR_RATE_FEE_RECEIVABLE_GL_CODE = "100064"; // Fees Receivable - POS Revenue Based
                                                                              // Financing

    private final JdbcTemplate jdbcTemplate;
    private final GLAccountRepository glAccountRepository;

    /**
     * Get the code_name for a payment type by its ID from the m_payment_type table.
     *
     * @param paymentTypeId
     *            The payment type ID
     * @return The code_name value, or null if not found
     */
    public String getPaymentTypeCodeName(Long paymentTypeId) {
        if (paymentTypeId == null) {
            return null;
        }
        try {
            String sql = "SELECT code_name FROM m_payment_type WHERE id = ?";
            return jdbcTemplate.queryForObject(sql, String.class, paymentTypeId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            log.debug("LOCAccountingHelper: No payment type found for ID {}", paymentTypeId);
            return null;
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Error fetching payment type code_name for ID {}: {}", paymentTypeId, e.getMessage());
            return null;
        }
    }

    /**
     * Check if the given payment type is a Disbursement of Invoice payment type by looking up code_name.
     *
     * @param paymentTypeId
     *            The payment type ID
     * @return true if code_name matches DISBURSEMENT_OF_INVOICE
     */
    public boolean isDisbursementOfInvoicePaymentType(Long paymentTypeId) {
        String codeName = getPaymentTypeCodeName(paymentTypeId);
        return DISBURSEMENT_OF_INVOICE_CODE_NAME.equals(codeName);
    }

    /**
     * Check if the given payment type disburses a Payable LOC drawdown out of the settlement savings account. Both
     * "Disbursement of Invoice" and "Payables Disbursement" are used for this.
     *
     * @param paymentTypeId
     *            The payment type ID
     * @return true if code_name matches DISBURSEMENT_OF_INVOICE or PAYABLES_DISBURSEMENT
     */
    public boolean isPayableLOCDisbursementPaymentType(Long paymentTypeId) {
        String codeName = getPaymentTypeCodeName(paymentTypeId);
        return DISBURSEMENT_OF_INVOICE_CODE_NAME.equals(codeName) || PAYABLES_DISBURSEMENT_CODE_NAME.equals(codeName);
    }

    /**
     * Check if the given payment type is an RBF Loan Disbursement payment type by looking up code_name.
     *
     * @param paymentTypeId
     *            The payment type ID
     * @return true if code_name matches RBF_LOAN_DISBURSEMENT
     */
    public boolean isRBFLoanDisbursementPaymentType(Long paymentTypeId) {
        String codeName = getPaymentTypeCodeName(paymentTypeId);
        return RBF_LOAN_DISBURSEMENT_CODE_NAME.equals(codeName);
    }

    /**
     * Check if the given payment type is a Processing Fee payment type by looking up code_name.
     *
     * @param paymentTypeId
     *            The payment type ID
     * @return true if code_name matches PROCESSING_FEE
     */
    public boolean isProcessingFeePaymentType(Long paymentTypeId) {
        String codeName = getPaymentTypeCodeName(paymentTypeId);
        return PROCESSING_FEE_CODE_NAME.equals(codeName);
    }

    /**
     * Get GL 200040 account (RBF Loan Payable - Working Capital - Revenue Finance). Looks up by GL code to avoid
     * hardcoding account ID.
     *
     * @return The GLAccount for RBF Loan Payable, or null if not found
     */
    public GLAccount getRBFGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(RBF_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", RBF_GL_CODE, e.getMessage());
            return null;
        }
    }

    public GLAccount getFactorRatePayableGLAccount() {
        return findGlAccount(FACTOR_RATE_PAYABLE_GL_CODE);
    }

    public GLAccount getFactorRateDeferredFeeGLAccount() {
        return findGlAccount(FACTOR_RATE_DEFERRED_FEE_GL_CODE);
    }

    public GLAccount getFactorRateClearingGLAccount() {
        return findGlAccount(FACTOR_RATE_CLEARING_GL_CODE);
    }

    public GLAccount getFactorRateFeeIncomeGLAccount() {
        return findGlAccount(FACTOR_RATE_FEE_INCOME_GL_CODE);
    }

    public GLAccount getFactorRateFeeReceivableGLAccount() {
        return findGlAccount(FACTOR_RATE_FEE_RECEIVABLE_GL_CODE);
    }

    private GLAccount findGlAccount(final String glCode) {
        try {
            return glAccountRepository.findOneByGlCode(glCode).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", glCode, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 200041 account (Receivable LOC Loan Payable - Invoice Discounting). Looks up by GL code to avoid
     * hardcoding account ID.
     *
     * @return The GLAccount for Receivable LOC Loan Payable, or null if not found
     */
    public GLAccount getReceivableLOCGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_RECEIVABLE_LOAN_PAYABLE_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_RECEIVABLE_LOAN_PAYABLE_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 200042 account (Payable LOC Loan Payable). Looks up by GL code to avoid hardcoding account ID.
     *
     * @return The GLAccount for Payable LOC Loan Payable, or null if not found
     */
    public GLAccount getPayableLOCGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(PAYABLE_LOC_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", PAYABLE_LOC_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 100062 account (Client Receivable Clearing Acc - Current Asset) for LOC Receivable deposits. Looks up by
     * GL code to avoid hardcoding account ID.
     *
     * @return The GLAccount for LOC Receivable Debit, or null if not found
     */
    public GLAccount getLOCReceivableDebitGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_RECEIVABLE_DEBIT_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_RECEIVABLE_DEBIT_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 200080 account (LOC - Clearing Account - Current Liability) for LOC Receivable deposits. Looks up by GL
     * code to avoid hardcoding account ID.
     *
     * @return The GLAccount for LOC Receivable Credit, or null if not found
     */
    public GLAccount getLOCReceivableCreditGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_RECEIVABLE_CREDIT_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_RECEIVABLE_CREDIT_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 100062 account (Client Receivable Clearing Acc - Current Asset) for LOC Payable deposits. Looks up by GL
     * code to avoid hardcoding account ID.
     *
     * @return The GLAccount for LOC Receivable Debit, or null if not found
     */
    public GLAccount getLOCPayableDebitGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_PAYABLE_DEBIT_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_PAYABLE_DEBIT_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 200080 account (LOC - Clearing Account) for LOC Payable refunds. Looks up by GL code to avoid hardcoding
     * account ID.
     *
     * @return The GLAccount for LOC Payable Credit, or null if not found
     */
    public GLAccount getLOCPayableCreditGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_PAYABLE_CREDIT_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_PAYABLE_CREDIT_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 200080 account (Payable Discounting / Financing - Normal Closure) for LOC Payable normal closure repayment
     * debits. Used when a Payable LOC loan is closed through normal EMI payments.
     *
     * @return The GLAccount for LOC Payable Normal Closure, or null if not found
     */
    public GLAccount getLOCPayableNormalClosureGLAccount() {
        try {
            return glAccountRepository.findOneByGlCode(LOC_PAYABLE_NORMAL_CLOSURE_GL_CODE).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", LOC_PAYABLE_NORMAL_CLOSURE_GL_CODE, e.getMessage());
            return null;
        }
    }

    /**
     * Get GL 300017 (Over Due Interest - LPI - Payable Financing) for Payable LOC penalty income.
     *
     * @return The GLAccount for Payable Financing LPI income, or null if not found
     */
    public GLAccount getLOCLPIIncomeGLAccount() {
        return findGlAccountByCode(LOC_LPI_INCOME_GL_CODE);
    }

    /**
     * Get GL 300014 (Over Due Interest - LPI - Invoice Discounting) for Receivable LOC penalty income.
     *
     * @return The GLAccount for Invoice Discounting LPI income, or null if not found
     */
    public GLAccount getReceivableLOCLPIIncomeGLAccount() {
        return findGlAccountByCode(LOC_RECEIVABLE_LPI_INCOME_GL_CODE);
    }

    /**
     * Get GL 100030 (Over Due Interest Charge Receivable), raised and settled on Invoice Financing late closure.
     *
     * @return The GLAccount for overdue interest receivable, or null if not found
     */
    public GLAccount getOverdueInterestReceivableGLAccount() {
        return findGlAccountByCode(OVERDUE_INTEREST_RECEIVABLE_GL_CODE);
    }

    /**
     * Get GL 300008 (Interest Income - Invoice Discounting - Receivable) credited by Invoice Financing accruals.
     *
     * @return The GLAccount for Invoice Financing interest income, or null if not found
     */
    public GLAccount getInvoiceFinancingInterestIncomeGLAccount() {
        return findGlAccountByCode(INVOICE_FINANCING_INTEREST_INCOME_GL_CODE);
    }

    /**
     * Get GL 100001 (bank) credited with the unearned upfront interest refunded on Receivable LOC foreclosure.
     *
     * @return The GLAccount for the unearned interest refund, or null if not found
     */
    public GLAccount getReceivableLOCUnearnedInterestRefundGLAccount() {
        return findGlAccountByCode(LOC_RECEIVABLE_UNEARNED_INTEREST_REFUND_GL_CODE);
    }

    /**
     * Get GL 200084 (Deferred Interest Income - Invoice Discounting) debited for unearned interest on Receivable LOC
     * foreclosure.
     *
     * @return The GLAccount for deferred interest income, or null if not found
     */
    public GLAccount getReceivableLOCDeferredInterestGLAccount() {
        return findGlAccountByCode(LOC_RECEIVABLE_DEFERRED_INTEREST_GL_CODE);
    }

    /**
     * Invoice value of a Receivable LOC loan from {@code m_loan_line_of_credit_params}.
     *
     * @param loanId
     *            The loan ID
     * @return The invoice amount, or null when the loan has no invoice params
     */
    public BigDecimal getInvoiceAmount(Long loanId) {
        String sql = "SELECT invoice_amount FROM m_loan_line_of_credit_params WHERE loan_id = ?";
        return jdbcTemplate.query(sql, rs -> rs.next() ? rs.getBigDecimal("invoice_amount") : null, loanId);
    }

    /**
     * Ledger balance (credits minus debits) of the given GL account across all journal entries of a loan's
     * transactions. Reversal entries are written with {@code reversed = false} while only the original is flagged, so
     * every entry is summed to let originals and reversals cancel out.
     *
     * @param loanId
     *            The loan ID
     * @param glAccountId
     *            The GL account ID (e.g. the product's Deferred Income account)
     * @return The credit balance, or ZERO when there are no entries
     */
    public BigDecimal getLoanCreditBalanceForGLAccount(Long loanId, Long glAccountId) {
        String sql = "SELECT COALESCE(SUM(CASE WHEN je.type_enum = ? THEN je.amount ELSE -je.amount END), 0) "
                + "FROM acc_gl_journal_entry je " + "JOIN m_loan_transaction lt ON lt.id = je.loan_transaction_id "
                + "WHERE lt.loan_id = ? AND je.account_id = ?";
        BigDecimal balance = jdbcTemplate.queryForObject(sql, BigDecimal.class, JournalEntryType.CREDIT.getValue(), loanId, glAccountId);
        return balance != null ? balance : BigDecimal.ZERO;
    }

    private GLAccount findGlAccountByCode(String glCode) {
        try {
            return glAccountRepository.findOneByGlCode(glCode).orElse(null);
        } catch (Exception e) {
            log.error("LOCAccountingHelper: Error finding GL account {}: {}", glCode, e.getMessage());
            return null;
        }
    }

    /**
     * Check if a loan transaction originated from a foreclosure (early closure) account transfer. Queries the
     * m_account_transfer_transaction and m_account_transfer_details tables to determine the transfer type. Returns true
     * if the transfer type is {@link AccountTransferType#LOAN_FORECLOSURE}.
     *
     * @param transactionId
     *            The loan transaction ID string (e.g., "L12345")
     * @return true if this was a foreclosure account transfer, false otherwise
     */
    public boolean isForeclosureAccountTransfer(String transactionId) {
        if (transactionId == null) {
            return false;
        }
        try {
            String numericId = transactionId.replace("L", "").trim();
            Long transactionNumericId = Long.parseLong(numericId);

            String sql = "SELECT atd.transfer_type " + "FROM m_account_transfer_transaction att "
                    + "JOIN m_account_transfer_details atd ON att.account_transfer_details_id = atd.id "
                    + "WHERE att.to_loan_transaction_id = ?";
            Integer transferType = jdbcTemplate.queryForObject(sql, Integer.class, transactionNumericId);
            return transferType != null && transferType.equals(AccountTransferType.LOAN_FORECLOSURE.getValue());
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            log.debug("LOCAccountingHelper: No account transfer found for loan transaction {}", transactionId);
            return false;
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Error checking foreclosure transfer type for transaction {}: {}", transactionId, e.getMessage());
            return false;
        }
    }

    /**
     * Get the loan product short name for a given loan ID by querying the database. This joins m_loan with
     * m_product_loan to get the product short name.
     *
     * @param loanId
     *            The loan ID (not loan product ID)
     * @return The loan product short name, or null if not found
     */
    public String getLoanProductShortNameByLoanId(Long loanId) {
        if (loanId == null) {
            return null;
        }

        try {
            String sql = "SELECT lp.short_name FROM m_loan l " + "JOIN m_product_loan lp ON l.product_id = lp.id " + "WHERE l.id = ?";
            return jdbcTemplate.queryForObject(sql, String.class, loanId);
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Failed to get loan product short name for loan ID {}: {}", loanId, e.getMessage());
            return null;
        }
    }

    /**
     * Get the loan product external ID for a given loan ID by querying the database. This joins m_loan with
     * m_product_loan to get the product external_id.
     *
     * @param loanId
     *            The loan ID (not loan product ID)
     * @return The loan product external ID, or null if not found
     */
    public String getLoanProductExternalIdByLoanId(Long loanId) {
        if (loanId == null) {
            return null;
        }

        try {
            String sql = "SELECT lp.external_id FROM m_loan l " + "JOIN m_product_loan lp ON l.product_id = lp.id " + "WHERE l.id = ?";
            return jdbcTemplate.queryForObject(sql, String.class, loanId);
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Failed to get loan product external ID for loan ID {}: {}", loanId, e.getMessage());
            return null;
        }
    }

    /**
     * Check if loan product is Payable LOC. Queries product external_id from database to identify Payable LOC products.
     *
     * @param loanProductId
     *            The loan product ID
     * @return true if it's a Payable LOC loan product
     */
    public boolean isPayableLOCProduct(Long loanProductId) {
        if (loanProductId == null) {
            return false;
        }

        try {
            String sql = "SELECT external_id FROM m_product_loan WHERE id = ?";
            String externalId = jdbcTemplate.queryForObject(sql, String.class, loanProductId);
            return PAYABLE_LOC_PRODUCT_EXTERNAL_ID.equals(externalId);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking Payable LOC loan product for loanProductId {}: {}", loanProductId,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Check if savings product is LOC Activation. Queries product short_name from database to identify LOC Activation
     * products.
     *
     * @param savingsProductId
     *            The savings product ID
     * @return true if it's an LOC Activation savings product
     */
    public boolean isLOCActivationSavingsProduct(Long savingsProductId) {
        if (savingsProductId == null) {
            return false;
        }

        try {
            String sql = "SELECT short_name FROM m_savings_product WHERE id = ?";
            String shortName = jdbcTemplate.queryForObject(sql, String.class, savingsProductId);
            return LOC_ACTIVATION_PRODUCT_SHORT_NAME.equals(shortName);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking LOC Activation savings product for savingsProductId {}: {}", savingsProductId,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Savings-to-savings transfers create no journal entries on either leg. A new transfer is recognised by
     * {@link SavingsToSavingsTransferContext}, set by the transfer service around both legs. A reversed leg (transfer
     * undo) is skipped only when it belongs to a savings-to-savings transfer and never had journal entries, so
     * transfers journalled before this rule still reverse normally.
     */
    public boolean isSavingsToSavingsTransferWithoutJournals(SavingsTransactionDTO transaction) {
        if (!transaction.isAccountTransfer()
                || !(transaction.getTransactionType().isDeposit() || transaction.getTransactionType().isWithdrawal())) {
            return false;
        }
        if (!transaction.isReversed()) {
            return SavingsToSavingsTransferContext.isActive();
        }
        final Long savingsTransactionId = Long.parseLong(transaction.getTransactionId());
        final String sql = """
                SELECT COUNT(*) FROM m_account_transfer_transaction att
                JOIN m_account_transfer_details d ON d.id = att.account_transfer_details_id
                WHERE (att.from_savings_transaction_id = ? OR att.to_savings_transaction_id = ?)
                  AND d.from_savings_account_id IS NOT NULL AND d.to_savings_account_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM acc_gl_journal_entry je WHERE je.savings_transaction_id = ?)
                """;
        final Integer count = jdbcTemplate.queryForObject(sql, Integer.class, savingsTransactionId, savingsTransactionId,
                savingsTransactionId);
        return count != null && count > 0;
    }

    /**
     * Check if savings product is the client Fallback Savings Account (short name FBSA).
     *
     * @param savingsProductId
     *            The savings product ID
     * @return true if it's the Fallback savings product
     */
    public boolean isFallbackSavingsProduct(Long savingsProductId) {
        if (savingsProductId == null) {
            return false;
        }

        try {
            String sql = "SELECT short_name FROM m_savings_product WHERE id = ?";
            String shortName = jdbcTemplate.queryForObject(sql, String.class, savingsProductId);
            return FALLBACK_SAVINGS_PRODUCT_SHORT_NAME.equals(shortName);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking Fallback savings product for savingsProductId {}: {}", savingsProductId,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Check if loan product is LOC Receivable. Queries product external_id from database to identify LOC Receivable
     * products.
     *
     * @param loanProductId
     *            The loan product ID
     * @return true if it's an LOC Receivable loan product
     */
    public boolean isLOCReceivableLoanProduct(Long loanProductId) {
        if (loanProductId == null) {
            return false;
        }

        try {
            String sql = "SELECT external_id FROM m_product_loan WHERE id = ?";
            String externalId = jdbcTemplate.queryForObject(sql, String.class, loanProductId);
            return LOC_RECEIVABLE_PRODUCT_EXTERNAL_ID.equals(externalId);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking LOC Receivable loan product for loanProductId {}: {}", loanProductId,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Check if the loan is a drawdown on a Receivable Non-Recourse LOC ({@code m_line_of_credit.product_type}). Lookup
     * failures propagate: callers must not treat an unknown loan as recourse.
     *
     * @param loanId
     *            The loan ID
     * @return true if the loan's LOC is RECEIVABLE_NON_RECOURSE
     */
    public boolean isNonRecourseLocLoan(Long loanId) {
        if (loanId == null) {
            return false;
        }
        String sql = """
                SELECT COUNT(*) FROM m_loan_line_of_credit_params mlcp
                JOIN m_line_of_credit loc ON loc.id = mlcp.line_of_credit_id
                WHERE mlcp.loan_id = ? AND loc.product_type = ?
                """;
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, loanId, RECEIVABLE_NON_RECOURSE_LOC_PRODUCT_TYPE);
        return count != null && count > 0;
    }

    /**
     * Check if the savings account belongs exclusively to Receivable Non-Recourse LOCs. Every LOC that uses it as the
     * settlement account and every loan associated with it must be non-recourse; a loan without a LOC counts as another
     * type. A savings account shared with other LOC types or plain loans is not treated as non-recourse. Lookup
     * failures propagate.
     *
     * @param savingsAccountId
     *            The savings account ID
     * @return true if the savings account only serves RECEIVABLE_NON_RECOURSE LOCs
     */
    public boolean isNonRecourseLocSavingsAccount(Long savingsAccountId) {
        if (savingsAccountId == null) {
            return false;
        }
        String sql = """
                SELECT loc.product_type FROM m_line_of_credit loc
                WHERE loc.settlement_savings_account_id = ?
                UNION
                SELECT COALESCE(loc.product_type, 'NONE') FROM m_portfolio_account_associations paa
                LEFT JOIN m_loan_line_of_credit_params mlcp ON mlcp.loan_id = paa.loan_account_id
                LEFT JOIN m_line_of_credit loc ON loc.id = mlcp.line_of_credit_id
                WHERE paa.linked_savings_account_id = ? AND paa.loan_account_id IS NOT NULL
                """;
        List<String> types = jdbcTemplate.queryForList(sql, String.class, savingsAccountId, savingsAccountId);
        return !types.isEmpty() && types.stream().allMatch(RECEIVABLE_NON_RECOURSE_LOC_PRODUCT_TYPE::equals);
    }

    /**
     * Check if the loan is a drawdown on a LOC whose journal entries are not posted to Odoo
     * ({@link LocProductType#isExcludedFromOdoo()}). Lookup failures propagate: callers must not treat an unknown loan
     * as postable.
     *
     * @param loanId
     *            The loan ID
     * @return true if the loan's LOC type is excluded from Odoo
     */
    public boolean isOdooExcludedLocLoan(Long loanId) {
        return isLocLoanOfType(loanId, LocProductType.odooExcludedTypes());
    }

    /**
     * Check if the loan is a drawdown on a full-disbursal receivable LOC
     * ({@link LocProductType#isFullDisbursalReceivable()}): no interest was deducted upfront. Lookup failures
     * propagate.
     *
     * @param loanId
     *            The loan ID
     * @return true if the loan's LOC type disburses the full funded amount
     */
    public boolean isFullDisbursalLocLoan(Long loanId) {
        return isLocLoanOfType(loanId, LocProductType.fullDisbursalReceivableTypes());
    }

    /**
     * Check if the loan is a drawdown on an Invoice Financing LOC: interest is accrued over the term and collected at
     * maturity, so nothing is deferred at disbursement. Lookup failures propagate.
     *
     * @param loanId
     *            The loan ID
     * @return true if the loan's LOC is RECEIVABLE_INVOICE_FINANCING
     */
    public boolean isInvoiceFinancingLocLoan(Long loanId) {
        return isLocLoanOfType(loanId, List.of(LocProductType.RECEIVABLE_INVOICE_FINANCING));
    }

    /**
     * Check if the savings account belongs exclusively to Invoice Financing LOCs. An account shared with another LOC
     * type or with a plain loan is not. Lookup failures propagate.
     *
     * @param savingsAccountId
     *            The savings account ID
     * @return true if the savings account only serves RECEIVABLE_INVOICE_FINANCING LOCs
     */
    public boolean isInvoiceFinancingLocSavingsAccount(Long savingsAccountId) {
        return containsOnlyInvoiceFinancing(findLocTypesOfSavingsAccount(savingsAccountId));
    }

    /**
     * Cash Margin savings (CMSA) belongs to the client, not to one LOC. It follows Invoice Financing only when every
     * LOC of that client is Invoice Financing; a mixed client keeps the CMSA product mapping.
     *
     * @param savingsAccountId
     *            The savings account ID
     * @return true if it is the Cash Margin account of an Invoice Financing only client
     */
    public boolean isInvoiceFinancingCashMarginAccount(Long savingsAccountId) {
        if (savingsAccountId == null) {
            return false;
        }
        final String sql = """
                SELECT DISTINCT loc.product_type FROM m_savings_account sa
                JOIN m_savings_product sp ON sp.id = sa.product_id
                JOIN m_line_of_credit loc ON loc.client_id = sa.client_id
                WHERE sa.id = ? AND sp.short_name = ?
                """;
        return containsOnlyInvoiceFinancing(jdbcTemplate.queryForList(sql, String.class, savingsAccountId, CASH_MARGIN_PRODUCT_SHORT_NAME));
    }

    /**
     * Classify a deposit or withdrawal (not an account transfer) on an Invoice Financing savings account. Used for both
     * the journal entries and the Odoo event, so the two always agree.
     *
     * @return the event, or empty when the transaction is not an Invoice Financing one or funds / pays the LOC
     *         activation fee, which keeps its own accounting
     */
    public Optional<InvoiceFinancingSavingsEvent> resolveInvoiceFinancingSavingsEvent(Long savingsAccountId, Long savingsProductId,
            Long paymentTypeId, boolean deposit) {
        final boolean servesInvoiceFinancing = isInvoiceFinancingLocSavingsAccount(savingsAccountId);
        if ((servesInvoiceFinancing && isCashMarginPaymentType(paymentTypeId)) || isInvoiceFinancingCashMarginAccount(savingsAccountId)) {
            return Optional
                    .of(deposit ? InvoiceFinancingSavingsEvent.CASH_MARGIN_RECEIVED : InvoiceFinancingSavingsEvent.CASH_MARGIN_RETURNED);
        }
        if (!servesInvoiceFinancing) {
            return Optional.empty();
        }
        // The settlement account can be the activation account: until a drawdown is linked, its money is the activation
        // fee
        if (isLOCActivationSavingsProduct(savingsProductId)
                && (isProcessingFeePaymentType(paymentTypeId) || !hasLinkedLoan(savingsAccountId))) {
            return Optional.empty();
        }
        if (deposit) {
            return Optional.of(InvoiceFinancingSavingsEvent.DEPOSIT);
        }
        return Optional.of(isDisbursementOfInvoicePaymentType(paymentTypeId) ? InvoiceFinancingSavingsEvent.PAYOUT
                : InvoiceFinancingSavingsEvent.REFUND);
    }

    private boolean hasLinkedLoan(Long savingsAccountId) {
        final String sql = """
                SELECT COUNT(*) FROM m_portfolio_account_associations
                WHERE linked_savings_account_id = ? AND association_type_enum = 1 AND loan_account_id IS NOT NULL
                """;
        final Integer count = jdbcTemplate.queryForObject(sql, Integer.class, savingsAccountId);
        return count != null && count > 0;
    }

    private static boolean containsOnlyInvoiceFinancing(List<String> locTypes) {
        return !locTypes.isEmpty() && locTypes.stream().allMatch(LocProductType.RECEIVABLE_INVOICE_FINANCING.name()::equals);
    }

    private boolean isLocLoanOfType(Long loanId, List<LocProductType> productTypes) {
        if (loanId == null || productTypes.isEmpty()) {
            return false;
        }
        final List<String> typeNames = productTypes.stream().map(LocProductType::name).toList();
        final String sql = """
                SELECT COUNT(*) FROM m_loan_line_of_credit_params mlcp
                JOIN m_line_of_credit loc ON loc.id = mlcp.line_of_credit_id
                WHERE mlcp.loan_id = ? AND loc.product_type IN (%s)
                """.formatted(String.join(", ", Collections.nCopies(typeNames.size(), "?")));
        final Object[] args = new Object[typeNames.size() + 1];
        args[0] = loanId;
        for (int i = 0; i < typeNames.size(); i++) {
            args[i + 1] = typeNames.get(i);
        }
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return count != null && count > 0;
    }

    /**
     * Check if the savings account belongs exclusively to LOCs excluded from Odoo. Every LOC that uses it as the
     * settlement account and every loan associated with it must be of an Odoo-excluded type; a loan without a LOC
     * counts as another type. A savings account shared with other LOC types or plain loans is posted. Lookup failures
     * propagate.
     *
     * @param savingsAccountId
     *            The savings account ID
     * @return true if the savings account only serves Odoo-excluded LOCs
     */
    public boolean isOdooExcludedLocSavingsAccount(Long savingsAccountId) {
        final List<String> types = findLocTypesOfSavingsAccount(savingsAccountId);
        final List<String> excludedTypeNames = LocProductType.odooExcludedTypes().stream().map(LocProductType::name).toList();
        return !types.isEmpty() && excludedTypeNames.containsAll(types);
    }

    /**
     * LOC types that use the savings account for settlement or through an associated loan; a loan without a LOC is
     * reported as {@code NONE}.
     */
    private List<String> findLocTypesOfSavingsAccount(Long savingsAccountId) {
        if (savingsAccountId == null) {
            return List.of();
        }
        final String sql = """
                SELECT loc.product_type FROM m_line_of_credit loc
                WHERE loc.settlement_savings_account_id = ?
                UNION
                SELECT COALESCE(loc.product_type, 'NONE') FROM m_portfolio_account_associations paa
                LEFT JOIN m_loan_line_of_credit_params mlcp ON mlcp.loan_id = paa.loan_account_id
                LEFT JOIN m_line_of_credit loc ON loc.id = mlcp.line_of_credit_id
                WHERE paa.linked_savings_account_id = ? AND paa.loan_account_id IS NOT NULL
                """;
        return jdbcTemplate.queryForList(sql, String.class, savingsAccountId, savingsAccountId);
    }

    /**
     * Check if loan product is RBF (Revenue Based Financing). Queries product short_name from database to identify RBF
     * products.
     *
     * @param loanProductId
     *            The loan product ID
     * @return true if it's an RBF loan product
     */
    /**
     * True only when every active loan linked to the savings account is a factor-rate product. A shared collection
     * account, such as one holding both PRBF and factor-rate loans, returns false so its journals stay unchanged.
     */
    public boolean isExclusiveFactorRateSavings(final Long savingsId) {
        if (savingsId == null) {
            return false;
        }
        try {
            final String sql = "SELECT DISTINCT COALESCE(pl.is_factor_rate_product, false) " + "FROM m_portfolio_account_associations paa "
                    + "JOIN m_loan la ON la.id = paa.loan_account_id " + "JOIN m_product_loan pl ON pl.id = la.product_id "
                    + "WHERE paa.linked_savings_account_id = ? AND paa.association_type_enum = 1 AND paa.is_active = true";
            final List<Boolean> flags = jdbcTemplate.queryForList(sql, Boolean.class, savingsId);
            return flags.size() == 1 && Boolean.TRUE.equals(flags.get(0));
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking exclusive factor-rate savings {}: {}", savingsId, e.getMessage());
            return false;
        }
    }

    public boolean isFactorRateBankPayoutPaymentType(final Long paymentTypeId) {
        return isRBFLoanDisbursementPaymentType(paymentTypeId) || "RBF Loan Disbursement".equals(getPaymentTypeValue(paymentTypeId));
    }

    public boolean isCashMarginPaymentType(final Long paymentTypeId) {
        return "Cash Margin Deposit".equals(getPaymentTypeValue(paymentTypeId));
    }

    private String getPaymentTypeValue(final Long paymentTypeId) {
        if (paymentTypeId == null) {
            return null;
        }
        try {
            return jdbcTemplate.queryForObject("SELECT value FROM m_payment_type WHERE id = ?", String.class, paymentTypeId);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error fetching payment type value for ID {}: {}", paymentTypeId, e.getMessage());
            return null;
        }
    }

    public boolean isRBFLoanProduct(Long loanProductId) {
        if (loanProductId == null) {
            return false;
        }

        try {
            String sql = "SELECT short_name FROM m_product_loan WHERE id = ?";
            String shortName = jdbcTemplate.queryForObject(sql, String.class, loanProductId);
            return RBF_PRODUCT_SHORT_NAME.equals(shortName);
        } catch (Exception e) {
            log.debug("LOCAccountingHelper: Error checking RBF loan product for loanProductId {}: {}", loanProductId, e.getMessage());
            return false;
        }
    }

    /**
     * Get the tax amount from the LOC charge linked to this savings account. This queries the LOC directly using the
     * settlement savings account ID (more reliable approach), similar to how the LOC API returns charge information.
     *
     * @param savingsAccountId
     *            The savings account ID
     * @return The tax amount from the LOC charges, or ZERO if not found
     */
    public BigDecimal getLOCChargeTaxAmountBySavingsAccount(Long savingsAccountId) {
        try {
            // Query the LOC charges directly using the settlement savings account ID
            // This is more reliable than querying through the paid_by table
            String sql = "SELECT COALESCE(SUM(lc.tax_amount), 0) " + "FROM m_line_of_credit loc "
                    + "JOIN m_line_of_credit_charge lc ON lc.line_of_credit_id = loc.id " + "WHERE loc.settlement_savings_account_id = ? "
                    + "AND lc.is_active = true " + "AND lc.is_paid_derived = false " + "AND lc.waived = false";

            BigDecimal taxAmount = jdbcTemplate.queryForObject(sql, BigDecimal.class, savingsAccountId);

            if (taxAmount != null && taxAmount.compareTo(BigDecimal.ZERO) > 0) {
                log.info("LOCAccountingHelper: Found LOC charge tax amount {} for savings account {}", taxAmount, savingsAccountId);
                return taxAmount;
            }

            // If no unpaid charges found, try to get from all active charges
            // This handles the case where the charge was just paid but journal entries are being created
            String sqlPaid = "SELECT COALESCE(SUM(lc.tax_amount), 0) " + "FROM m_line_of_credit loc "
                    + "JOIN m_line_of_credit_charge lc ON lc.line_of_credit_id = loc.id " + "WHERE loc.settlement_savings_account_id = ? "
                    + "AND lc.is_active = true";

            taxAmount = jdbcTemplate.queryForObject(sqlPaid, BigDecimal.class, savingsAccountId);

            if (taxAmount != null && taxAmount.compareTo(BigDecimal.ZERO) > 0) {
                log.info("LOCAccountingHelper: Found LOC charge tax amount {} (from all charges) for savings account {}", taxAmount,
                        savingsAccountId);
                return taxAmount;
            }

            return BigDecimal.ZERO;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            log.debug("LOCAccountingHelper: No LOC found for savings account {}", savingsAccountId);
            return BigDecimal.ZERO;
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Error getting LOC charge tax amount for savings account {}: {}", savingsAccountId,
                    e.getMessage());
            return BigDecimal.ZERO;
        }
    }

    /**
     * Get the tax amount from the LOC charge linked to this savings transaction. This queries the
     * m_line_of_credit_charge_paid_by table to find the linked LOC charge, then gets the tax_amount from the
     * m_line_of_credit_charge table.
     *
     * @param transactionId
     *            The savings transaction ID (e.g., "S12345")
     * @return The tax amount from the LOC charge, or ZERO if not found
     */
    public BigDecimal getLOCChargeTaxAmount(String transactionId) {
        try {
            // Extract numeric transaction ID from string like "S14119"
            String numericId = transactionId.replace("S", "").trim();
            Long transactionNumericId = Long.parseLong(numericId);

            // Query the LOC charge tax amount via the paid_by link table
            String sql = "SELECT COALESCE(SUM(lc.tax_amount), 0) " + "FROM m_line_of_credit_charge_paid_by pb "
                    + "JOIN m_line_of_credit_charge lc ON lc.id = pb.line_of_credit_charge_id "
                    + "WHERE pb.savings_account_transaction_id = ?";

            BigDecimal taxAmount = jdbcTemplate.queryForObject(sql, BigDecimal.class, transactionNumericId);

            if (taxAmount != null && taxAmount.compareTo(BigDecimal.ZERO) > 0) {
                log.info("LOCAccountingHelper: Found LOC charge tax amount {} for savings transaction {}", taxAmount, transactionId);
                return taxAmount;
            }

            return BigDecimal.ZERO;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            log.debug("LOCAccountingHelper: No LOC charge found for savings transaction {}", transactionId);
            return BigDecimal.ZERO;
        } catch (Exception e) {
            log.warn("LOCAccountingHelper: Error getting LOC charge tax amount for transaction {}: {}", transactionId, e.getMessage());
            return BigDecimal.ZERO;
        }
    }
}
