package com.crediblex.fineract.accounting.journalentry.service;

import com.crediblex.fineract.accounting.journalentry.CustomAccountingProcessorHelper;
import com.crediblex.fineract.accounting.journalentry.journalentry.CustomLoanDTO;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.closure.domain.GLClosure;
import org.apache.fineract.accounting.common.AccountingConstants;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.LoanDTO;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.CashBasedAccountingProcessorForLoan;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.core.service.MathUtil;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.loanaccount.data.LoanTransactionEnumData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Custom Cash-Based Accounting Processor for Loans
 *
 * Hardcoded RBF logic: For RBF loan products, uses GL 200040 instead of LIABILITY_TRANSFER when disbursing to savings
 * accounts.
 */
@Slf4j
@Primary
@Component
public class CustomCashBasedAccountingProcessorForLoan extends CashBasedAccountingProcessorForLoan {

    @Autowired
    private CustomAccountingProcessorHelper customAccountingProcessorHelper;

    @Autowired
    private GLAccountRepository glAccountRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private LOCAccountingHelper locAccountingHelper;

    public CustomCashBasedAccountingProcessorForLoan(AccountingProcessorHelper helper,
            JournalEntryWritePlatformService journalEntryWritePlatformService) {
        super(helper, journalEntryWritePlatformService);
    }

    @Override
    public void createJournalEntriesForLoan(final LoanDTO loanDTO) {
        final Long officeId = loanDTO.getOfficeId();
        final GLClosure latestGLClosure = this.helper.getLatestClosureByBranch(officeId);
        final Long loanProductId = loanDTO.getLoanProductId();
        final String currencyCode = loanDTO.getCurrencyCode();
        final Office office = this.helper.getOfficeById(officeId);
        for (final LoanTransactionDTO loanTransactionDTO : loanDTO.getNewLoanTransactions()) {
            final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();
            final String transactionId = loanTransactionDTO.getTransactionId();
            final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();
            final Long loanId = loanDTO.getLoanId();
            final LoanTransactionEnumData transactionType = loanTransactionDTO.getTransactionType();

            this.helper.checkForBranchClosures(latestGLClosure, transactionDate);

            if (loanTransactionDTO.isReversed()) {
                journalEntryWritePlatformService.createJournalEntryForReversedLoanTransaction(transactionDate, transactionId, officeId);
                continue;
            }

            /** Handle Disbursements **/
            if (transactionType.isDisbursement()) {
                createJournalEntriesForDisbursements(loanDTO, loanTransactionDTO, office);
            }
            /***
             * Logic for repayments, repayments at disbursement (except charge adjustment)
             ***/
            else if ((transactionType.isRepaymentType() && !transactionType.isChargeAdjustment())
                    || transactionType.isRepaymentAtDisbursement() || transactionType.isChargePayment()
                    || transactionType.isVatDeductionAtDisbursement()) {
                createJournalEntriesForRepayments(loanDTO, loanTransactionDTO, office);
            }

            /** Logic for handling recovery payments **/
            else if (transactionType.isRecoveryRepayment()) {
                createJournalEntriesForRecoveryRepayments(loanDTO, loanTransactionDTO, office);
            }

            /** Logic for Refunds of Overpayments **/
            else if (transactionType.isRefund()) {
                createJournalEntriesForRefund(loanDTO, loanTransactionDTO, office);
            }

            /** Logic for Credit Balance Refunds **/
            else if (transactionType.isCreditBalanceRefund()) {
                createJournalEntriesForCreditBalanceRefund(loanDTO, loanTransactionDTO, office);
            }

            /***
             * Only principal write off affects cash based accounting (interest and fee write off need not be
             * considered). Debit losses written off and credit Loan Portfolio
             **/
            else if (transactionType.isWriteOff()) {
                final BigDecimal principalAmount = loanTransactionDTO.getPrincipal();
                if (principalAmount != null && principalAmount.compareTo(BigDecimal.ZERO) > 0) {
                    this.helper.createJournalEntriesForLoan(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.LOSSES_WRITTEN_OFF.getValue(),
                            AccountingConstants.CashAccountsForLoan.LOAN_PORTFOLIO.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, principalAmount);

                }
            } else if (transactionType.isInitiateTransfer() || transactionType.isApproveTransfer()
                    || transactionType.isWithdrawTransfer()) {
                createJournalEntriesForTransfers(loanDTO, loanTransactionDTO, office);
            }
            /** Logic for Refunds of Active Loans **/
            else if (transactionType.isRefundForActiveLoans()) {
                createJournalEntriesForRefundForActiveLoan(loanDTO, loanTransactionDTO, office);
            }
            // Logic for Chargebacks
            else if (transactionType.isChargeback()) {
                createJournalEntriesForChargeback(loanDTO, loanTransactionDTO, office);
            }
            // Logic for Charge Adjustment
            else if (transactionType.isChargeAdjustment()) {
                createJournalEntriesForChargeAdjustment(loanDTO, loanTransactionDTO, office);
            }
            // Logic for Charge-Off
            else if (transactionType.isChargeoff()) {
                createJournalEntriesForChargeOff(loanDTO, loanTransactionDTO, office);
            }
        }
    }

    /**
     * Debit loan Portfolio and credit Fund source for a Disbursement <br/>
     *
     * @param loanDTOSuper
     * @param loanTransactionDTO
     * @param office
     */
    @Override
    protected void createJournalEntriesForDisbursements(final LoanDTO loanDTOSuper, final LoanTransactionDTO loanTransactionDTO,
            final Office office) {
        // loan properties
        final CustomLoanDTO loanDTO = (CustomLoanDTO) loanDTOSuper;
        final Long loanProductId = loanDTO.getLoanProductId();
        final Long loanId = loanDTO.getLoanId();
        final String currencyCode = loanDTO.getCurrencyCode();

        // transaction properties
        final String transactionId = loanTransactionDTO.getTransactionId();
        final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();
        final BigDecimal overpaymentPortion = loanTransactionDTO.getOverPayment() != null ? loanTransactionDTO.getOverPayment()
                : BigDecimal.ZERO;
        final BigDecimal principalPortion = loanTransactionDTO.getAmount().subtract(overpaymentPortion);
        final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();

        if (MathUtil.isGreaterThanZero(principalPortion)) {
            debitLoanPortfolio(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    principalPortion);
        }

        if (MathUtil.isGreaterThanZero(overpaymentPortion)) {
            this.helper.createDebitJournalEntryForLoan(office, currencyCode, AccountingConstants.CashAccountsForLoan.OVERPAYMENT.getValue(),
                    loanProductId, paymentTypeId, loanId, transactionId, transactionDate, overpaymentPortion);
        }
        if (loanTransactionDTO.isLoanToLoanTransfer()) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.ASSET_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, loanTransactionDTO.getAmount());
        } else if (loanDTO.isFactorRateEnabled()) {
            postFactorRateDisbursement(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    loanTransactionDTO.getAmount());
        } else if (loanTransactionDTO.isAccountTransfer()) {
            // For account transfers (disburse to savings):
            // - RBF products: Use GL 200040 directly
            // - Non-RBF products: Use LIABILITY_TRANSFER financial activity
            if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                log.info("CustomCashBasedAccountingProcessorForLoan: RBF product detected - Using GL 200040 for loan product {}",
                        loanProductId);

                // Get GL 200040 account
                GLAccount rbfGLAccount = locAccountingHelper.getRBFGLAccount();
                if (rbfGLAccount == null) {
                    log.warn("CustomCashBasedAccountingProcessorForLoan: GL 200040 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // RBF: Credit GL 200040 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), rbfGLAccount);
                    log.info("CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 200040 for RBF disbursement");
                }
            } else if (locAccountingHelper.isFactoringLocLoan(loanId)) {
                creditFactoringPayable(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate);
            } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                log.info("CustomCashBasedAccountingProcessorForLoan: Receivable LOC product detected - Using GL 200041 for loan product {}",
                        loanProductId);

                // Get GL 200041 account
                GLAccount receivableLOCGLAccount = locAccountingHelper.getReceivableLOCGLAccount();
                if (receivableLOCGLAccount == null) {
                    log.warn("CustomCashBasedAccountingProcessorForLoan: GL 200041 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // Receivable LOC: Credit GL 200041 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), receivableLOCGLAccount);
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 200041 for Receivable LOC disbursement");
                }
            } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                log.info("CustomCashBasedAccountingProcessorForLoan: Payable LOC product detected - Using GL 200042 for loan product {}",
                        loanProductId);

                // Get GL 200042 account
                GLAccount payableLOCGLAccount = locAccountingHelper.getPayableLOCGLAccount();
                if (payableLOCGLAccount == null) {
                    log.warn("CustomCashBasedAccountingProcessorForLoan: GL 200042 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // Payable LOC: Credit GL 200042 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), payableLOCGLAccount);
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 200042 for Payable LOC disbursement");
                }
            } else {
                log.debug("CustomCashBasedAccountingProcessorForLoan: Standard product, using default LIABILITY_TRANSFER");
                this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
            }

        } else {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.CashAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, loanTransactionDTO.getAmount());
        }
    }

    @Override
    protected void createJournalEntriesForLoanRepayments(LoanDTO loanDTO, LoanTransactionDTO loanTransactionDTO, Office office) {
        // loan properties
        final Long loanProductId = loanDTO.getLoanProductId();
        final Long loanId = loanDTO.getLoanId();
        final String currencyCode = loanDTO.getCurrencyCode();

        // transaction properties
        final String transactionId = loanTransactionDTO.getTransactionId();
        final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();
        final BigDecimal principalAmount = loanTransactionDTO.getPrincipal();
        final BigDecimal interestAmount = loanTransactionDTO.getInterest();
        final BigDecimal feesAmount = loanTransactionDTO.getFees();
        final BigDecimal penaltiesAmount = loanTransactionDTO.getPenalties();
        final BigDecimal overPaymentAmount = loanTransactionDTO.getOverPayment();
        final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();

        BigDecimal totalDebitAmount = new BigDecimal(0);
        Map<Integer, BigDecimal> debitAccountMapForGoodwillCredit = new LinkedHashMap<>();

        if (principalAmount != null && principalAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(principalAmount);
            creditLoanPortfolio(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    principalAmount);
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, principalAmount,
                        AccountingConstants.CashAccountsForLoan.GOODWILL_CREDIT.getValue(), debitAccountMapForGoodwillCredit,
                        paymentTypeId);
            }
        }

        if (interestAmount != null && interestAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(interestAmount);
            creditInterestIncome(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    interestAmount);
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, interestAmount,
                        AccountingConstants.CashAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_INTEREST.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
            }
        }

        if (feesAmount != null && feesAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(feesAmount);

            if (loanTransactionDTO.getTransactionType().isVatDeductionAtDisbursement()) {
                this.customAccountingProcessorHelper.createCreditJournalEntryForLoanCharges(office, currencyCode, loanId, transactionId,
                        transactionDate, feesAmount, loanTransactionDTO.getFeePayments());
            } else {
                // For RBF loans with foreclosure charges, use Early Settlement Fee Revenue (GL 300002)
                if (locAccountingHelper.isRBFLoanProduct(loanProductId) && isForeclosureCharge(loanTransactionDTO)) {
                    GLAccount earlySettlementFeeRevenue = glAccountRepository.findOneByGlCode("300002").orElse(null);
                    if (earlySettlementFeeRevenue != null) {
                        this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                feesAmount, earlySettlementFeeRevenue);
                        log.info(
                                "CustomCashBasedAccountingProcessorForLoan: Using GL 300002 (Early Settlement Fee Revenue) for RBF foreclosure fees");
                    } else {
                        log.warn("CustomCashBasedAccountingProcessorForLoan: GL 300002 not found, falling back to INCOME_FROM_FEES");
                        this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                                AccountingConstants.CashAccountsForLoan.INCOME_FROM_FEES.getValue(), loanProductId, loanId, transactionId,
                                transactionDate, feesAmount, loanTransactionDTO.getFeePayments());
                    }
                } else {
                    this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.INCOME_FROM_FEES.getValue(), loanProductId, loanId, transactionId,
                            transactionDate, feesAmount, loanTransactionDTO.getFeePayments());
                }
            }
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, feesAmount,
                        AccountingConstants.CashAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_FEES.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
            }
        }

        if (penaltiesAmount != null && penaltiesAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(penaltiesAmount);

            // RBF uses GL 300015. Payable Financing uses GL 300017. Invoice Discounting uses GL 300014.
            if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                // Use hardcoded GL 300015 for RBF overdue interest penalty income
                GLAccount rbfPenaltyIncomeAccount = glAccountRepository.findOneByGlCode("300015").orElse(null);
                if (rbfPenaltyIncomeAccount != null) {
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Using GL 300015 (Over Due Interest - LPI - RBF) for RBF penalty income, amount: {}",
                            penaltiesAmount);
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            penaltiesAmount, rbfPenaltyIncomeAccount);
                } else {
                    log.warn(
                            "CustomCashBasedAccountingProcessorForLoan: GL 300015 (Over Due Interest - LPI - RBF) not found for RBF product {}. Falling back to default INCOME_FROM_PENALTIES.",
                            loanProductId);
                    this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), loanProductId, loanId, transactionId,
                            transactionDate, penaltiesAmount, loanTransactionDTO.getPenaltyPayments());
                }
            } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                GLAccount locLPIIncomeAccount = locAccountingHelper.getLOCLPIIncomeGLAccount();
                if (locLPIIncomeAccount != null) {
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Using GL 300017 (Over Due Interest - LPI - Payable Financing) for penalty income, product {}, amount: {}",
                            loanProductId, penaltiesAmount);
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            penaltiesAmount, locLPIIncomeAccount);
                } else {
                    log.warn(
                            "CustomCashBasedAccountingProcessorForLoan: GL 300017 (Over Due Interest - LPI - Payable Financing) not found for product {}. Falling back to default INCOME_FROM_PENALTIES.",
                            loanProductId);
                    this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), loanProductId, loanId, transactionId,
                            transactionDate, penaltiesAmount, loanTransactionDTO.getPenaltyPayments());
                }
            } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                GLAccount receivableLpiIncomeAccount = locAccountingHelper.getReceivableLOCLPIIncomeGLAccount();
                if (receivableLpiIncomeAccount != null) {
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Using GL 300014 (Over Due Interest - LPI - Invoice Discounting) for penalty income, product {}, amount: {}",
                            loanProductId, penaltiesAmount);
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            penaltiesAmount, receivableLpiIncomeAccount);
                } else {
                    log.warn(
                            "CustomCashBasedAccountingProcessorForLoan: GL 300014 (Over Due Interest - LPI - Invoice Discounting) not found for product {}. Falling back to default INCOME_FROM_PENALTIES.",
                            loanProductId);
                    this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), loanProductId, loanId, transactionId,
                            transactionDate, penaltiesAmount, loanTransactionDTO.getPenaltyPayments());
                }
            } else {
                // Non-RBF, non-LOC products: Use default logic
                this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                        AccountingConstants.CashAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), loanProductId, loanId, transactionId,
                        transactionDate, penaltiesAmount, loanTransactionDTO.getPenaltyPayments());
            }

            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, penaltiesAmount,
                        AccountingConstants.CashAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_PENALTY.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
            }
        }

        if (overPaymentAmount != null && overPaymentAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(overPaymentAmount);
            if (locAccountingHelper.isFactoringLocLoan(loanId) && locAccountingHelper.getFactoringPayableGLAccount() != null) {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, overPaymentAmount,
                        locAccountingHelper.getFactoringPayableGLAccount());
            } else {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, AccountingConstants.CashAccountsForLoan.OVERPAYMENT,
                        loanProductId, paymentTypeId, loanId, transactionId, transactionDate, overPaymentAmount);
            }
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, overPaymentAmount,
                        AccountingConstants.CashAccountsForLoan.GOODWILL_CREDIT.getValue(), debitAccountMapForGoodwillCredit,
                        paymentTypeId);
            }
        }

        /*** create a single debit entry for the entire amount **/
        if (loanTransactionDTO.isLoanToLoanTransfer()) {
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.ASSET_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, totalDebitAmount);
        } else if (loanDTO instanceof CustomLoanDTO factorRateLoan && factorRateLoan.isFactorRateEnabled()) {
            GLAccount clearing = locAccountingHelper.getFactorRateClearingGLAccount();
            if (clearing != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, totalDebitAmount,
                        clearing);
            } else {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, totalDebitAmount);
            }
        } else if (locAccountingHelper.isFactoringLocLoan(loanId)) {
            debitFactoringClearing(office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    totalDebitAmount);
        } else if (loanTransactionDTO.isAccountTransfer()) {
            // For account transfers (repayment from savings to loan):
            // - RBF products: Use GL 210003 (Working Capital Loan)
            // - LOC Receivable (LRL) products: Use GL 210003 (Working Capital Loan)
            // - LOC Payable (LPLL) products: Use GL 200080 for early/foreclosure closure, GL 200080 for normal closure
            // - Other products: Use LIABILITY_TRANSFER financial activity
            if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                log.info("CustomCashBasedAccountingProcessorForLoan: RBF product detected - Using GL 210003 for repayment");
                GLAccount rbfRepaymentGLAccount = glAccountRepository.findOneByGlCode("210003").orElse(null);
                if (rbfRepaymentGLAccount != null) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            totalDebitAmount, rbfRepaymentGLAccount);
                    log.info("CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 210003 for RBF repayment");
                } else {
                    log.warn("CustomCashBasedAccountingProcessorForLoan: GL 210003 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, totalDebitAmount);
                }
            } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                log.info("CustomCashBasedAccountingProcessorForLoan: Receivable LOC product detected - Using GL 210003 for repayment");
                GLAccount locReceivableRepaymentGLAccount = glAccountRepository.findOneByGlCode("210003").orElse(null);
                if (locReceivableRepaymentGLAccount != null) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            totalDebitAmount, locReceivableRepaymentGLAccount);
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 210003 for Receivable LOC repayment");
                } else {
                    log.warn("CustomCashBasedAccountingProcessorForLoan: GL 210003 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, totalDebitAmount);
                }
            } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                // LOC Payable (LPLL): Early closure (foreclosure) → GL 200080; Normal closure → GL 200080
                boolean isForeclosure = locAccountingHelper.isForeclosureAccountTransfer(transactionId);
                if (isForeclosure) {
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Payable LOC early closure (foreclosure) detected - Using GL 200080 for loan product {}",
                            loanProductId);
                    GLAccount earlyCLosureGLAccount = locAccountingHelper.getLOCPayableCreditGLAccount();
                    if (earlyCLosureGLAccount != null) {
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                totalDebitAmount, earlyCLosureGLAccount);
                        log.info(
                                "CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 200080 for Payable LOC early closure");
                    } else {
                        log.warn(
                                "CustomCashBasedAccountingProcessorForLoan: GL 200080 not found for Payable LOC early closure, falling back to LIABILITY_TRANSFER");
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, totalDebitAmount);
                    }
                } else {
                    log.info(
                            "CustomCashBasedAccountingProcessorForLoan: Payable LOC normal closure detected - Using GL 200080 for loan product {}",
                            loanProductId);
                    GLAccount normalClosureGLAccount = locAccountingHelper.getLOCPayableNormalClosureGLAccount();
                    if (normalClosureGLAccount != null) {
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                totalDebitAmount, normalClosureGLAccount);
                        log.info(
                                "CustomCashBasedAccountingProcessorForLoan: Journal entry created with GL 200080 for Payable LOC normal closure");
                    } else {
                        log.warn(
                                "CustomCashBasedAccountingProcessorForLoan: GL 200080 not found for Payable LOC normal closure, falling back to LIABILITY_TRANSFER");
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, totalDebitAmount);
                    }
                }
            } else {
                log.debug("CustomCashBasedAccountingProcessorForLoan: Standard product, using default LIABILITY_TRANSFER");
                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, totalDebitAmount);
            }
        } else {
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {

                // create debit entries
                for (Map.Entry<Integer, BigDecimal> debitEntry : debitAccountMapForGoodwillCredit.entrySet()) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode, debitEntry.getKey(), loanProductId, paymentTypeId,
                            loanId, transactionId, transactionDate, debitEntry.getValue());
                }

            } else {

                if (!loanTransactionDTO.getTransactionType().isRepaymentAtDisbursement()
                        && !loanTransactionDTO.getTransactionType().isVatDeductionAtDisbursement()) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.CashAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, totalDebitAmount);
                }
            }
        }

        /**
         * Charge Refunds have an extra refund related pair of journal entries in addition to those related to the
         * repayment above
         ***/
        if (totalDebitAmount.compareTo(BigDecimal.ZERO) > 0 && loanTransactionDTO.getTransactionType().isChargeRefund()) {
            Integer incomeAccount = this.helper.getValueForFeeOrPenaltyIncomeAccount(loanTransactionDTO.getChargeRefundChargeType());
            this.helper.createJournalEntriesForLoan(office, currencyCode, incomeAccount,
                    AccountingConstants.CashAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, totalDebitAmount);
        }
    }

    /**
     * Check if the transaction is a foreclosure charge
     */
    private boolean isForeclosureCharge(LoanTransactionDTO loanTransactionDTO) {
        try {
            if (loanTransactionDTO.getFeePayments() != null && !loanTransactionDTO.getFeePayments().isEmpty()) {
                for (var feePayment : loanTransactionDTO.getFeePayments()) {
                    Long chargeId = feePayment.getChargeId();
                    if (chargeId != null) {
                        String sql = "SELECT name FROM m_charge WHERE id = ?";
                        String chargeName = this.jdbcTemplate.queryForObject(sql, String.class, chargeId);
                        if (chargeName != null) {
                            String lowerName = chargeName.toLowerCase();
                            if (lowerName.contains("foreclosure") || lowerName.contains("early settlement")
                                    || lowerName.contains("prepayment") || lowerName.contains("early closure")) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("CustomCashBasedAccountingProcessorForLoan: Error checking foreclosure charge: {}", e.getMessage());
        }
        return false;
    }

    private void postFactorRateDisbursement(final CustomLoanDTO loanDTO, final Office office, final String currencyCode,
            final Long loanProductId, final Long paymentTypeId, final Long loanId, final String transactionId,
            final LocalDate transactionDate, final BigDecimal disbursementAmount) {
        final BigDecimal payableAmount = loanDTO.getNetDisbursalAmount() != null ? loanDTO.getNetDisbursalAmount() : disbursementAmount;
        final GLAccount payable = locAccountingHelper.getFactorRatePayableGLAccount();
        if (payable != null && MathUtil.isGreaterThanZero(payableAmount)) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, payableAmount,
                    payable);
        } else if (MathUtil.isGreaterThanZero(payableAmount)) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, payableAmount);
        }

        final BigDecimal feeAmount = loanDTO.getFactorRateFeeAmount();
        if (feeAmount != null && feeAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount feeReceivable = locAccountingHelper.getFactorRateFeeReceivableGLAccount();
            final GLAccount deferredFee = locAccountingHelper.getFactorRateDeferredFeeGLAccount();
            if (feeReceivable != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feeAmount,
                        feeReceivable);
            }
            if (deferredFee != null) {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feeAmount,
                        deferredFee);
            }
        }

        final BigDecimal taxAmount = loanDTO.getFactorRateTaxAmount();
        if (taxAmount != null && taxAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount vat = glAccountRepository.findOneByGlCode(LOCAccountingHelper.LOC_ACTIVATION_VAT_GL_CODE).orElse(null);
            if (vat != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, taxAmount, vat);
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, taxAmount, vat);
            }
        }
    }

    private void debitLoanPortfolio(final CustomLoanDTO loanDTO, final Office office, final String currencyCode, final Long loanProductId,
            final Long paymentTypeId, final Long loanId, final String transactionId, final LocalDate transactionDate,
            final BigDecimal amount) {
        if (locAccountingHelper.isFactoringLocLoan(loanId)) {
            final GLAccount factoringReceivable = locAccountingHelper.getFactoringLoanReceivableGLAccount();
            if (factoringReceivable != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, amount,
                        factoringReceivable);
                return;
            }
        }
        this.helper.createDebitJournalEntryForLoan(office, currencyCode, AccountingConstants.CashAccountsForLoan.LOAN_PORTFOLIO.getValue(),
                loanProductId, paymentTypeId, loanId, transactionId, transactionDate, amount);
    }

    private void creditLoanPortfolio(final LoanDTO loanDTO, final Office office, final String currencyCode, final Long loanProductId,
            final Long paymentTypeId, final Long loanId, final String transactionId, final LocalDate transactionDate,
            final BigDecimal amount) {
        if (locAccountingHelper.isFactoringLocLoan(loanId)) {
            final GLAccount factoringReceivable = locAccountingHelper.getFactoringLoanReceivableGLAccount();
            if (factoringReceivable != null) {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, amount,
                        factoringReceivable);
                return;
            }
        }
        this.helper.createCreditJournalEntryForLoan(office, currencyCode, AccountingConstants.CashAccountsForLoan.LOAN_PORTFOLIO,
                loanProductId, paymentTypeId, loanId, transactionId, transactionDate, amount);
    }

    private void creditInterestIncome(final LoanDTO loanDTO, final Office office, final String currencyCode, final Long loanProductId,
            final Long paymentTypeId, final Long loanId, final String transactionId, final LocalDate transactionDate,
            final BigDecimal amount) {
        if (locAccountingHelper.isFactoringLocLoan(loanId)) {
            final GLAccount factoringIncome = locAccountingHelper.getFactoringInterestIncomeGLAccount();
            if (factoringIncome != null) {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, amount,
                        factoringIncome);
                return;
            }
        }
        this.helper.createCreditJournalEntryForLoan(office, currencyCode, AccountingConstants.CashAccountsForLoan.INTEREST_ON_LOANS,
                loanProductId, paymentTypeId, loanId, transactionId, transactionDate, amount);
    }

    private void creditFactoringPayable(final CustomLoanDTO loanDTO, final Office office, final String currencyCode,
            final Long loanProductId, final Long paymentTypeId, final Long loanId, final String transactionId,
            final LocalDate transactionDate) {
        final GLAccount payable = locAccountingHelper.getFactoringPayableGLAccount();
        if (payable != null) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                    loanDTO.getNetDisbursalAmount(), payable);
        } else {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
        }
    }

    private void debitFactoringClearing(final Office office, final String currencyCode, final Long loanProductId, final Long paymentTypeId,
            final Long loanId, final String transactionId, final LocalDate transactionDate, final BigDecimal amount) {
        BigDecimal cashMarginAmount = BigDecimal.ZERO;
        if (locAccountingHelper.isFactoringLoanFullySettled(loanId) && !locAccountingHelper.hasOtherActiveFactoringLoansOnSameLoc(loanId)) {
            cashMarginAmount = locAccountingHelper.getOutstandingFactoringCashMarginForLoan(loanId);
            if (cashMarginAmount.compareTo(amount) > 0) {
                cashMarginAmount = amount;
            }
        }
        final BigDecimal clearingAmount = amount.subtract(cashMarginAmount);
        final GLAccount clearing = locAccountingHelper.getFactoringClearingGLAccount();
        if (clearing != null) {
            if (clearingAmount.compareTo(BigDecimal.ZERO) > 0) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, clearingAmount,
                        clearing);
            }
        } else {
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, clearingAmount.compareTo(BigDecimal.ZERO) > 0 ? clearingAmount : amount);
        }
        if (cashMarginAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount cashMargin = locAccountingHelper.getFactoringCashMarginGLAccount();
            if (cashMargin != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, cashMarginAmount,
                        cashMargin);
            } else if (clearing != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, cashMarginAmount,
                        clearing);
            }
        }
    }
}
