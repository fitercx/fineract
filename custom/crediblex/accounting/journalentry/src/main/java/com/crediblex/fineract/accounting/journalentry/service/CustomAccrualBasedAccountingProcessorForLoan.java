package com.crediblex.fineract.accounting.journalentry.service;

import com.crediblex.fineract.accounting.journalentry.CustomAccountingProcessorHelper;
import com.crediblex.fineract.accounting.journalentry.data.CustomChargePaymentDTO;
import com.crediblex.fineract.accounting.journalentry.journalentry.CustomLoanDTO;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.common.AccountingConstants;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.data.LoanDTO;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.AccrualBasedAccountingProcessorForLoan;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.accounting.producttoaccountmapping.domain.ProductToGLAccountMapping;
import org.apache.fineract.accounting.producttoaccountmapping.domain.ProductToGLAccountMappingRepository;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.MathUtil;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.PortfolioProductType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Primary
@Component
@Slf4j
public class CustomAccrualBasedAccountingProcessorForLoan extends AccrualBasedAccountingProcessorForLoan {

    @Autowired
    protected CustomAccountingProcessorHelper customAccountingProcessorHelper;

    @Autowired
    private ProductToGLAccountMappingRepository accountMappingRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.apache.fineract.accounting.glaccount.domain.GLAccountRepository glAccountRepository;

    @Autowired
    private LOCAccountingHelper locAccountingHelper;

    public CustomAccrualBasedAccountingProcessorForLoan(AccountingProcessorHelper helper,
            JournalEntryWritePlatformService journalEntryWritePlatformService) {
        super(helper, journalEntryWritePlatformService);
    }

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

        // create journal entries for the disbursement
        if (MathUtil.isGreaterThanZero(principalPortion)) {
            debitLoanPortfolio(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    principalPortion);
        }
        if (MathUtil.isGreaterThanZero(overpaymentPortion)) {
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.AccrualAccountsForLoan.OVERPAYMENT.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, overpaymentPortion);
        }

        // LOC Receivable: Post upfront interest and fee receivables with deferred income.
        // Factoring follows the Factoring journal sheet: disbursal is principal only, and interest is accrued later.
        if (loanDTO.isLocReceivable() && loanDTO.isPeriodicAccrualBasedAccountingEnabled()) {
            // 1. Upfront Interest Receivable -> Deferred Income
            BigDecimal totalInterest = loanDTO.getTotalContractualInterest();
            if (MathUtil.isGreaterThanZero(totalInterest) && !locAccountingHelper.isFactoringLocLoan(loanId)) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, totalInterest);
                this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, totalInterest);
            }

            // 2. Upfront Fee Receivable (gross) -> Fee Income (net) + Tax Liability (tax)
            // Fees are recognized as income immediately at disbursement (NOT deferred)
            BigDecimal totalFees = loanDTO.getTotalDisbursementFees();
            BigDecimal totalFeesTax = loanDTO.getTotalDisbursementFeesTax();
            BigDecimal netFees = totalFees.subtract(totalFeesTax);

            if (MathUtil.isGreaterThanZero(totalFees)) {
                // DR Fees Receivable (gross amount including tax)
                debitFeesReceivable(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                        totalFees);

                // CR Income From Fees (net amount - recognized immediately)
                if (MathUtil.isGreaterThanZero(netFees)) {
                    creditFeeIncome(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                            netFees);
                }

                // CR Tax Liability (tax portion)
                // First try product-level mapping, then fall back to charge's tax group GL account
                if (MathUtil.isGreaterThanZero(totalFeesTax)) {
                    ProductToGLAccountMapping taxLiabilityMapping = accountMappingRepository.findCoreProductToFinAccountMapping(
                            loanProductId, PortfolioProductType.LOAN.getValue(),
                            AccountingConstants.AccrualAccountsForLoan.LIABILITY_FROM_TAXES.getValue());

                    if (taxLiabilityMapping != null) {
                        // Use product-level mapping if configured
                        this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.AccrualAccountsForLoan.LIABILITY_FROM_TAXES.getValue(), loanProductId, paymentTypeId,
                                loanId, transactionId, transactionDate, totalFeesTax);
                    } else if (loanDTO.getTaxLiabilityGLAccountId() != null) {
                        // Fall back to tax liability GL account from charge's tax group
                        GLAccount taxLiabilityAccount = glAccountRepository.findById(loanDTO.getTaxLiabilityGLAccountId())
                                .orElseThrow(() -> new IllegalStateException(
                                        "Tax liability GL account not found for ID: " + loanDTO.getTaxLiabilityGLAccountId()));
                        this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                totalFeesTax, taxLiabilityAccount);
                        log.info(
                                "Using tax liability GL account {} from charge's tax group for loan {} (ID: {}) since product-level mapping is not configured.",
                                loanDTO.getTaxLiabilityGLAccountId(), loanId, loanId);
                    } else {
                        log.warn(
                                "Tax liability mapping not found for loan product {} (ID: {}) and no tax GL account from charge's tax group. "
                                        + "Skipping tax liability journal entry for loan {} (ID: {}). "
                                        + "Please configure the 'LIABILITY FROM TAXES' chart of accounts mapping for this loan product or ensure charges have tax groups with GL accounts configured.",
                                loanProductId, loanProductId, loanId, loanId);
                        // Note: If tax liability mapping is missing, the tax portion will be included in the net fees
                        // income
                        // This may not be the desired accounting behavior, but prevents the disbursement from failing
                    }
                }
            }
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
            // - Receivable LOC products: Use GL 200041 directly
            // - Other products: Use LIABILITY_TRANSFER financial activity
            if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                log.info("CustomAccrualBasedAccountingProcessorForLoan: RBF product detected - Using GL 200040 for loan product {}",
                        loanProductId);

                // Get GL 200040 account
                GLAccount rbfGLAccount = locAccountingHelper.getRBFGLAccount();
                if (rbfGLAccount == null) {
                    log.warn("CustomAccrualBasedAccountingProcessorForLoan: GL 200040 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // RBF: Credit GL 200040 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), rbfGLAccount);
                    log.info("CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 200040 for RBF disbursement");
                }
            } else if (locAccountingHelper.isFactoringLocLoan(loanId)) {
                creditFactoringPayable(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate);
            } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                log.info(
                        "CustomAccrualBasedAccountingProcessorForLoan: Receivable LOC product detected - Using GL 200041 for loan product {}",
                        loanProductId);

                // Get GL 200041 account
                GLAccount receivableLOCGLAccount = locAccountingHelper.getReceivableLOCGLAccount();
                if (receivableLOCGLAccount == null) {
                    log.warn("CustomAccrualBasedAccountingProcessorForLoan: GL 200041 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // Receivable LOC: Credit GL 200041 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), receivableLOCGLAccount);
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 200041 for Receivable LOC disbursement");
                }
            } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                log.info("CustomAccrualBasedAccountingProcessorForLoan: Payable LOC product detected - Using GL 200042 for loan product {}",
                        loanProductId);

                // Get GL 200042 account
                GLAccount payableLOCGLAccount = locAccountingHelper.getPayableLOCGLAccount();
                if (payableLOCGLAccount == null) {
                    log.warn("CustomAccrualBasedAccountingProcessorForLoan: GL 200042 not found, falling back to LIABILITY_TRANSFER");
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
                } else {
                    // Payable LOC: Credit GL 200042 directly
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                            loanDTO.getNetDisbursalAmount(), payableLOCGLAccount);
                    log.info(
                            "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 200042 for Payable LOC disbursement");
                }
            } else {
                log.debug("CustomAccrualBasedAccountingProcessorForLoan: Standard product, using default LIABILITY_TRANSFER");
                this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
            }
        } else {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.AccrualAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, loanTransactionDTO.getAmount());
        }
    }

    @Override
    public void createJournalEntriesForLoansRepaymentAndWriteOffs(final LoanDTO loanDTO, final LoanTransactionDTO loanTransactionDTO,
            final Office office, final boolean writeOff, final boolean isIncomeFromFee) {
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
        final BigDecimal taxesAmount = loanTransactionDTO.getTaxes();
        final BigDecimal penaltiesAmount = loanTransactionDTO.getPenalties();
        final BigDecimal overPaymentAmount = loanTransactionDTO.getOverPayment();
        final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();

        BigDecimal totalDebitAmount = new BigDecimal(0);

        Map<GLAccount, BigDecimal> accountMap = new LinkedHashMap<>();
        Map<Integer, BigDecimal> debitAccountMapForGoodwillCredit = new LinkedHashMap<>();

        // handle principal payment or writeOff
        if (principalAmount != null && principalAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(principalAmount);
            GLAccount account = loanPortfolioAccount(loanDTO, loanProductId, paymentTypeId);
            accountMap.put(account, principalAmount);
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, principalAmount,
                        AccountingConstants.AccrualAccountsForLoan.GOODWILL_CREDIT.getValue(), debitAccountMapForGoodwillCredit,
                        paymentTypeId);
            }
        }

        // handle interest payment of writeOff
        if (interestAmount != null && interestAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(interestAmount);
            GLAccount account = resolveInterestReceivableAccount(loanDTO, loanProductId, paymentTypeId);
            if (accountMap.containsKey(account)) {
                BigDecimal amount = accountMap.get(account).add(interestAmount);
                accountMap.put(account, amount);
            } else {
                accountMap.put(account, interestAmount);
            }
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, interestAmount,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_INTEREST.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
            }
        }

        // handle fees payment of writeOff
        if (feesAmount != null && feesAmount.compareTo(BigDecimal.ZERO) > 0) {

            totalDebitAmount = totalDebitAmount.add(feesAmount);

            if (isIncomeFromFee) {
                this.helper.createCreditJournalEntryForLoanCharges(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(), loanProductId, loanId, transactionId,
                        transactionDate, feesAmount, loanTransactionDTO.getFeePayments());
            } else if (loanTransactionDTO.getTransactionType().isVatDeductionAtDisbursement()) {
                // For VAT deduction at disbursement, use the sum of tax amounts from the
                // fee payments as the total amount for the advanced accounting helper.
                // This aligns the helper's integrity check with the actual VAT being
                // posted in this transaction, even when VAT is collected across multiple
                // tranches.
                BigDecimal totalVatForTransaction = BigDecimal.ZERO;
                if (loanTransactionDTO.getFeePayments() != null) {
                    totalVatForTransaction = loanTransactionDTO.getFeePayments().stream().filter(Objects::nonNull)
                            .filter(CustomChargePaymentDTO.class::isInstance).map(CustomChargePaymentDTO.class::cast)
                            .map(CustomChargePaymentDTO::getTaxAmount).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
                }
                this.customAccountingProcessorHelper.createCreditJournalEntryForLoanCharges(office, currencyCode, loanId, transactionId,
                        transactionDate, totalVatForTransaction, loanTransactionDTO.getFeePayments());
            } else {
                // For RBF loans with foreclosure charges, use Early Settlement Fee Revenue (GL 300002)
                if (locAccountingHelper.isRBFLoanProduct(loanProductId) && isForeclosureCharge(loanTransactionDTO)) {
                    GLAccount earlySettlementFeeRevenue = glAccountRepository.findOneByGlCode("300002").orElse(null);
                    if (earlySettlementFeeRevenue != null) {
                        this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                feesAmount, earlySettlementFeeRevenue);
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300002 (Early Settlement Fee Revenue) for RBF foreclosure fees");
                    } else {
                        log.warn("CustomAccrualBasedAccountingProcessorForLoan: GL 300002 not found, falling back to FEES_RECEIVABLE");
                        GLAccount account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(), paymentTypeId);
                        if (accountMap.containsKey(account)) {
                            BigDecimal amount = accountMap.get(account).add(feesAmount);
                            accountMap.put(account, amount);
                        } else {
                            accountMap.put(account, feesAmount);
                        }
                    }
                } else {
                    GLAccount account = feesReceivableAccount(loanDTO, loanProductId, paymentTypeId);
                    if (accountMap.containsKey(account)) {
                        BigDecimal amount = accountMap.get(account).add(feesAmount);
                        accountMap.put(account, amount);
                    } else {
                        accountMap.put(account, feesAmount);
                    }
                }
            }
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, feesAmount,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_FEES.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
            }
        }

        // handle taxes payment
        if (taxesAmount != null && taxesAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(taxesAmount);
            if (loanTransactionDTO.getTransactionType().isRepayment()) {
                this.customAccountingProcessorHelper.createJournalEntriesForInstallmentChargeTaxes(office, currencyCode, loanId,
                        transactionId, transactionDate, taxesAmount, loanTransactionDTO.getTaxPayments());
            }
        }

        // handle penalties payment of writeOff
        if (penaltiesAmount != null && penaltiesAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(penaltiesAmount);

            // Handle different transaction types
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, penaltiesAmount,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_GOODWILL_CREDIT_PENALTY.getValue(),
                        debitAccountMapForGoodwillCredit, paymentTypeId);
                GLAccount account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_RECOVERY.getValue(), paymentTypeId);
                if (accountMap.containsKey(account)) {
                    BigDecimal amount = accountMap.get(account).add(penaltiesAmount);
                    accountMap.put(account, amount);
                } else {
                    accountMap.put(account, penaltiesAmount);
                }
            } else if (loanTransactionDTO.getTransactionType().isRepayment()) {
                // For repayments: RBF uses GL 300015, Payable Financing uses GL 300017,
                // Invoice Discounting uses GL 300014. Other products use INCOME_FROM_RECOVERY.
                GLAccount account;
                if (loanDTO instanceof CustomLoanDTO factorRateLoan && factorRateLoan.isFactorRateEnabled()) {
                    account = locAccountingHelper.getFactorRateFeeIncomeGLAccount();
                    if (account == null) {
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(), paymentTypeId);
                    }
                } else if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                    // Use hardcoded GL 300015 for RBF overdue interest penalty income on repayments
                    account = glAccountRepository.findOneByGlCode("300015").orElse(null);
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300015 (Over Due Interest - LPI - RBF) not found for RBF product {}. Falling back to default INCOME_FROM_RECOVERY.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_RECOVERY.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300015 (Over Due Interest - LPI - RBF) for RBF penalty income on repayment, amount: {}",
                                penaltiesAmount);
                    }
                } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                    account = locAccountingHelper.getLOCLPIIncomeGLAccount();
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300017 (Over Due Interest - LPI - Payable Financing) not found for product {}. Falling back to default INCOME_FROM_RECOVERY.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_RECOVERY.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300017 (Over Due Interest - LPI - Payable Financing) for penalty income on repayment, amount: {}",
                                penaltiesAmount);
                    }
                } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                    account = locAccountingHelper.getReceivableLOCLPIIncomeGLAccount();
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300014 (Over Due Interest - LPI - Invoice Discounting) not found for product {}. Falling back to default INCOME_FROM_RECOVERY.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_RECOVERY.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300014 (Over Due Interest - LPI - Invoice Discounting) for penalty income on repayment, amount: {}",
                                penaltiesAmount);
                    }
                } else {
                    // Non-RBF, non-LOC: Use default INCOME_FROM_RECOVERY
                    account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                            AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_RECOVERY.getValue(), paymentTypeId);
                }
                if (accountMap.containsKey(account)) {
                    BigDecimal amount = accountMap.get(account).add(penaltiesAmount);
                    accountMap.put(account, amount);
                } else {
                    accountMap.put(account, penaltiesAmount);
                }
            } else if (isIncomeFromFee) {
                // RBF uses GL 300015. Payable Financing uses GL 300017. Invoice Discounting uses GL 300014.
                GLAccount account;
                if (loanDTO instanceof CustomLoanDTO factorRateLoan && factorRateLoan.isFactorRateEnabled()) {
                    account = locAccountingHelper.getFactorRateFeeIncomeGLAccount();
                    if (account == null) {
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(), paymentTypeId);
                    }
                } else if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                    // Use hardcoded GL 300015 for RBF overdue interest penalty income
                    account = glAccountRepository.findOneByGlCode("300015").orElse(null);
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300015 (Over Due Interest - LPI - RBF) not found for RBF product {}. Falling back to default INCOME_FROM_PENALTIES.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300015 (Over Due Interest - LPI - RBF) for RBF penalty income, amount: {}",
                                penaltiesAmount);
                    }
                } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                    account = locAccountingHelper.getLOCLPIIncomeGLAccount();
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300017 (Over Due Interest - LPI - Payable Financing) not found for product {}. Falling back to default INCOME_FROM_PENALTIES.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300017 (Over Due Interest - LPI - Payable Financing) for penalty income, amount: {}",
                                penaltiesAmount);
                    }
                } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                    account = locAccountingHelper.getReceivableLOCLPIIncomeGLAccount();
                    if (account == null) {
                        log.warn(
                                "CustomAccrualBasedAccountingProcessorForLoan: GL 300014 (Over Due Interest - LPI - Invoice Discounting) not found for product {}. Falling back to default INCOME_FROM_PENALTIES.",
                                loanProductId);
                        account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), paymentTypeId);
                    } else {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Using GL 300014 (Over Due Interest - LPI - Invoice Discounting) for penalty income, amount: {}",
                                penaltiesAmount);
                    }
                } else {
                    account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                            AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_PENALTIES.getValue(), paymentTypeId);
                }
                if (accountMap.containsKey(account)) {
                    BigDecimal amount = accountMap.get(account).add(penaltiesAmount);
                    accountMap.put(account, amount);
                } else {
                    accountMap.put(account, penaltiesAmount);
                }
            } else {
                GLAccount account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                        AccountingConstants.AccrualAccountsForLoan.PENALTIES_RECEIVABLE.getValue(), paymentTypeId);
                if (accountMap.containsKey(account)) {
                    BigDecimal amount = accountMap.get(account).add(penaltiesAmount);
                    accountMap.put(account, amount);
                } else {
                    accountMap.put(account, penaltiesAmount);
                }
            }
        }

        if (overPaymentAmount != null && overPaymentAmount.compareTo(BigDecimal.ZERO) > 0) {
            totalDebitAmount = totalDebitAmount.add(overPaymentAmount);
            GLAccount account = factoringOverpaymentAccount(loanId);
            if (account == null) {
                account = this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                        AccountingConstants.AccrualAccountsForLoan.OVERPAYMENT.getValue(), paymentTypeId);
            }
            if (accountMap.containsKey(account)) {
                BigDecimal amount = accountMap.get(account).add(overPaymentAmount);
                accountMap.put(account, amount);
            } else {
                accountMap.put(account, overPaymentAmount);
            }
            if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                populateDebitAccountEntry(loanProductId, overPaymentAmount,
                        AccountingConstants.AccrualAccountsForLoan.GOODWILL_CREDIT.getValue(), debitAccountMapForGoodwillCredit,
                        paymentTypeId);
            }
        }

        for (Map.Entry<GLAccount, BigDecimal> entry : accountMap.entrySet()) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, entry.getValue(),
                    entry.getKey());
        }

        // LOC Receivable: Recognize deferred income when interest/fees are actually repaid
        // Combine interest and fees to avoid multiple entries to the same Deferred Income account
        if (loanDTO instanceof CustomLoanDTO) {
            CustomLoanDTO customLoanDTO = (CustomLoanDTO) loanDTO;
            if (customLoanDTO.isLocReceivable() && customLoanDTO.isPeriodicAccrualBasedAccountingEnabled() && !writeOff
                    && !locAccountingHelper.isFactoringLocLoan(loanId)) {

                // For LOC receivable: Only unwind deferred income for unaccrued interest (early payment scenario)
                // Fees are NOT included in deferred income - they are installment fees handled through standard accrual
                if (interestAmount != null && interestAmount.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal totalInterestCharged = customLoanDTO.getTotalInterestCharged() != null
                            ? customLoanDTO.getTotalInterestCharged()
                            : BigDecimal.ZERO;
                    BigDecimal totalAccruedInterest = customLoanDTO.getTotalAccruedInterest() != null
                            ? customLoanDTO.getTotalAccruedInterest()
                            : BigDecimal.ZERO;
                    BigDecimal unaccruedInterest = totalInterestCharged.subtract(totalAccruedInterest);

                    // Only unwind if there's unaccrued interest (early payment scenario)
                    if (unaccruedInterest.compareTo(BigDecimal.ZERO) > 0) {
                        // DR Deferred Income
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, unaccruedInterest);

                        // CR Interest On Loans for unaccrued interest
                        creditInterestIncome(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId,
                                transactionDate, unaccruedInterest);
                    }
                }
            }
        }

        /**
         * Exclude DEBIT entry for Repayments of Fees at Disbursement and VAT Deduction at Disbursement
         **/
        if (totalDebitAmount.compareTo(BigDecimal.ZERO) > 0 && isDebitAccountEntryPermitted(loanTransactionDTO)) {
            if (writeOff) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.LOSSES_WRITTEN_OFF.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, totalDebitAmount);
            } else {
                if (loanTransactionDTO.isLoanToLoanTransfer()) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                            AccountingConstants.FinancialActivity.ASSET_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, totalDebitAmount);
                } else if (loanDTO instanceof CustomLoanDTO factorRateLoan && factorRateLoan.isFactorRateEnabled()) {
                    GLAccount clearing = locAccountingHelper.getFactorRateClearingGLAccount();
                    if (clearing != null) {
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                totalDebitAmount, clearing);
                        log.info("Factor rate repayment debited GL {} for loan {}", LOCAccountingHelper.FACTOR_RATE_CLEARING_GL_CODE,
                                loanId);
                    } else {
                        log.warn("GL {} not found, falling back to LIABILITY_TRANSFER for factor rate loan {}",
                                LOCAccountingHelper.FACTOR_RATE_CLEARING_GL_CODE, loanId);
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, totalDebitAmount);
                    }
                } else if (locAccountingHelper.isFactoringLocLoan(loanId)) {
                    debitFactoringClearing(office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                            totalDebitAmount, writeOff);
                } else if (loanTransactionDTO.isAccountTransfer()) {
                    // For account transfers (repayment from savings to loan):
                    // - RBF products: Use GL 210003 (Working Capital Loan)
                    // - Receivable LOC (LRL) products: Use GL 210003 (Working Capital Loan)
                    // - Payable LOC (LPLL) products: Use GL 200080 for early/foreclosure closure, GL 200080 for normal
                    // closure
                    // - Other products: Use LIABILITY_TRANSFER financial activity
                    if (locAccountingHelper.isRBFLoanProduct(loanProductId)) {
                        log.info("CustomAccrualBasedAccountingProcessorForLoan: RBF product detected - Using GL 210003 for repayment");
                        GLAccount rbfRepaymentGLAccount = glAccountRepository.findOneByGlCode("210003").orElse(null);
                        if (rbfRepaymentGLAccount != null) {
                            this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                    totalDebitAmount, rbfRepaymentGLAccount);
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 210003 for RBF repayment");
                        } else {
                            log.warn(
                                    "CustomAccrualBasedAccountingProcessorForLoan: GL 210003 not found, falling back to LIABILITY_TRANSFER");
                            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId,
                                    loanId, transactionId, transactionDate, totalDebitAmount);
                        }
                    } else if (locAccountingHelper.isLOCReceivableLoanProduct(loanProductId)) {
                        log.info(
                                "CustomAccrualBasedAccountingProcessorForLoan: Receivable LOC product detected - Using GL 210003 for repayment");
                        GLAccount receivableLOCRepaymentGLAccount = glAccountRepository.findOneByGlCode("200080").orElse(null);
                        if (receivableLOCRepaymentGLAccount != null) {
                            this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                    totalDebitAmount, receivableLOCRepaymentGLAccount);
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 210003 for Receivable LOC repayment");
                        } else {
                            log.warn(
                                    "CustomAccrualBasedAccountingProcessorForLoan: GL 210003 not found, falling back to LIABILITY_TRANSFER");
                            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId,
                                    loanId, transactionId, transactionDate, totalDebitAmount);
                        }
                    } else if (locAccountingHelper.isPayableLOCProduct(loanProductId)) {
                        // LOC Payable (LPLL): Early closure (foreclosure) → GL 200080; Normal closure → GL 200080
                        boolean isForeclosure = locAccountingHelper.isForeclosureAccountTransfer(transactionId);
                        if (isForeclosure) {
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForLoan: Payable LOC early closure (foreclosure) detected - Using GL 200080 for loan product {}",
                                    loanProductId);
                            GLAccount earlyClosureGLAccount = locAccountingHelper.getLOCPayableCreditGLAccount();
                            if (earlyClosureGLAccount != null) {
                                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                        totalDebitAmount, earlyClosureGLAccount);
                                log.info(
                                        "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 200080 for Payable LOC early closure");
                            } else {
                                log.warn(
                                        "CustomAccrualBasedAccountingProcessorForLoan: GL 200080 not found for Payable LOC early closure, falling back to LIABILITY_TRANSFER");
                                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId,
                                        loanId, transactionId, transactionDate, totalDebitAmount);
                            }
                        } else {
                            log.info(
                                    "CustomAccrualBasedAccountingProcessorForLoan: Payable LOC normal closure detected - Using GL 200080 for loan product {}",
                                    loanProductId);
                            GLAccount normalClosureGLAccount = locAccountingHelper.getLOCPayableNormalClosureGLAccount();
                            if (normalClosureGLAccount != null) {
                                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                                        totalDebitAmount, normalClosureGLAccount);
                                log.info(
                                        "CustomAccrualBasedAccountingProcessorForLoan: Journal entry created with GL 200080 for Payable LOC normal closure");
                            } else {
                                log.warn(
                                        "CustomAccrualBasedAccountingProcessorForLoan: GL 200080 not found for Payable LOC normal closure, falling back to LIABILITY_TRANSFER");
                                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                        AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId,
                                        loanId, transactionId, transactionDate, totalDebitAmount);
                            }
                        }
                    } else {
                        log.debug("CustomAccrualBasedAccountingProcessorForLoan: Standard product, using default LIABILITY_TRANSFER");
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, totalDebitAmount);
                    }
                } else {
                    if (loanTransactionDTO.getTransactionType().isGoodwillCredit()) {
                        // create debit entries
                        for (Map.Entry<Integer, BigDecimal> debitEntry : debitAccountMapForGoodwillCredit.entrySet()) {
                            this.helper.createDebitJournalEntryForLoan(office, currencyCode, debitEntry.getKey().intValue(), loanProductId,
                                    paymentTypeId, loanId, transactionId, transactionDate, debitEntry.getValue());
                        }

                    } else {
                        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                                AccountingConstants.AccrualAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId,
                                transactionId, transactionDate, totalDebitAmount);
                    }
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
                    AccountingConstants.AccrualAccountsForLoan.FUND_SOURCE.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                    transactionDate, totalDebitAmount);
        }
    }

    /**
     * The foreclosure refund group runs after every transaction in the batch is posted, so the Deferred Income balance
     * it reads already includes accruals and reversals created alongside the foreclosure, whatever their order.
     */
    @Override
    public void createJournalEntriesForLoan(final LoanDTO loanDTO) {
        super.createJournalEntriesForLoan(loanDTO);
        postForeclosureRefundGroups(loanDTO);
    }

    void postForeclosureRefundGroups(final LoanDTO loanDTO) {
        if (!(loanDTO instanceof CustomLoanDTO customLoanDTO) || !customLoanDTO.isLocReceivable()
                || !customLoanDTO.isPeriodicAccrualBasedAccountingEnabled()) {
            return;
        }
        for (final LoanTransactionDTO loanTransactionDTO : loanDTO.getNewLoanTransactions()) {
            if (!loanTransactionDTO.getTransactionType().isRepayment()) {
                continue;
            }
            if (loanTransactionDTO.isReversed()) {
                this.journalEntryWritePlatformService.createJournalEntryForReversedLoanTransaction(loanTransactionDTO.getTransactionDate(),
                        loanTransactionDTO.getTransactionId() + LOCAccountingHelper.FORECLOSURE_REFUND_TRANSACTION_SUFFIX,
                        loanDTO.getOfficeId());
            } else if (locAccountingHelper.isForeclosureAccountTransfer(loanTransactionDTO.getTransactionId())) {
                postForeclosureRefundGroup(loanDTO, loanTransactionDTO);
            }
        }
    }

    /**
     * Second, self-balancing journal entry group for a Receivable LOC foreclosure, posted under {@code L<txn>-R}:
     * <ul>
     * <li>DR LOC Clearing (200080) / CR bank (100001): refund of invoice value not needed to settle the loan. Not
     * posted for Receivable Non-Recourse loans: interest was never deducted upfront, so there is nothing to
     * refund.</li>
     * <li>DR Deferred Interest Income (200084) / CR Interest Receivable (100035): unearned upfront interest</li>
     * </ul>
     */
    private void postForeclosureRefundGroup(final LoanDTO loanDTO, final LoanTransactionDTO loanTransactionDTO) {
        final Long loanId = loanDTO.getLoanId();
        final String currencyCode = loanDTO.getCurrencyCode();
        final Long loanTransactionId = Long.valueOf(loanTransactionDTO.getTransactionId());
        final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();

        final GLAccount deferredIncomeMapping = this.helper.getLinkedGLAccountForLoanProduct(loanDTO.getLoanProductId(),
                AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), loanTransactionDTO.getPaymentTypeId());
        final BigDecimal unearnedInterest = locAccountingHelper.getLoanCreditBalanceForGLAccount(loanId, deferredIncomeMapping.getId());

        final boolean isNonRecourse = locAccountingHelper.isNonRecourseLocLoan(loanId);
        BigDecimal refundAmount = BigDecimal.ZERO;
        if (!isNonRecourse) {
            final BigDecimal invoiceAmount = locAccountingHelper.getInvoiceAmount(loanId);
            if (invoiceAmount == null) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.foreclosure.invoice.amount.missing",
                        "Invoice amount is not recorded for loan " + loanId + "; cannot post the foreclosure refund entries", loanId);
            }
            refundAmount = invoiceAmount.subtract(loanTransactionDTO.getAmount());
        }

        final boolean postRefund = MathUtil.isGreaterThanZero(refundAmount);
        final boolean postUnearned = MathUtil.isGreaterThanZero(unearnedInterest);
        if (!postRefund && !postUnearned) {
            return;
        }

        final GLAccount clearingAccount = requireGlAccount(locAccountingHelper.getLOCPayableCreditGLAccount(),
                LOCAccountingHelper.LOC_PAYABLE_CREDIT_GL_CODE, loanId);
        final GLAccount bankAccount = requireGlAccount(locAccountingHelper.getReceivableLOCUnearnedInterestRefundGLAccount(),
                LOCAccountingHelper.LOC_RECEIVABLE_UNEARNED_INTEREST_REFUND_GL_CODE, loanId);
        final GLAccount deferredInterestAccount = requireGlAccount(locAccountingHelper.getReceivableLOCDeferredInterestGLAccount(),
                LOCAccountingHelper.LOC_RECEIVABLE_DEFERRED_INTEREST_GL_CODE, loanId);
        final GLAccount interestReceivableAccount = resolveInterestReceivableAccount(loanDTO, loanDTO.getLoanProductId(),
                loanTransactionDTO.getPaymentTypeId());

        final Office office = this.helper.getOfficeById(loanDTO.getOfficeId());
        final String suffix = LOCAccountingHelper.FORECLOSURE_REFUND_TRANSACTION_SUFFIX;
        if (postRefund) {
            customAccountingProcessorHelper.createLoanJournalEntryUnderSuffixedId(office, currencyCode, clearingAccount, loanId,
                    loanTransactionId, suffix, transactionDate, refundAmount, JournalEntryType.DEBIT);
            customAccountingProcessorHelper.createLoanJournalEntryUnderSuffixedId(office, currencyCode, bankAccount, loanId,
                    loanTransactionId, suffix, transactionDate, refundAmount, JournalEntryType.CREDIT);
        }
        if (postUnearned) {
            customAccountingProcessorHelper.createLoanJournalEntryUnderSuffixedId(office, currencyCode, deferredInterestAccount, loanId,
                    loanTransactionId, suffix, transactionDate, unearnedInterest, JournalEntryType.DEBIT);
            customAccountingProcessorHelper.createLoanJournalEntryUnderSuffixedId(office, currencyCode, interestReceivableAccount, loanId,
                    loanTransactionId, suffix, transactionDate, unearnedInterest, JournalEntryType.CREDIT);
        }
        log.info("Receivable LOC foreclosure L{}{} on loan {}: refund {}, unearned interest {}", loanTransactionId, suffix, loanId,
                postRefund ? refundAmount : BigDecimal.ZERO, postUnearned ? unearnedInterest : BigDecimal.ZERO);
    }

    private static GLAccount requireGlAccount(final GLAccount account, final String glCode, final Long loanId) {
        if (account == null) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.foreclosure.refund.gl.missing",
                    "GL account " + glCode + " is not configured; cannot post the foreclosure refund entries for loan " + loanId, loanId,
                    glCode);
        }
        return account;
    }

    private boolean isDebitAccountEntryPermitted(final LoanTransactionDTO loanTransactionDTO) {
        return !loanTransactionDTO.getTransactionType().isVatDeductionAtDisbursement()
                && !loanTransactionDTO.getTransactionType().isRepaymentAtDisbursement();
    }

    /**
     * Override parent's protected method to handle journal entries for accruals. For LOC receivable with periodic
     * accrual, this unwinds deferred income instead of creating new receivables. For non-LOC loans, this delegates to
     * the parent class logic.
     */
    @Override
    protected void createJournalEntriesForAccruals(final LoanDTO loanDTOSuper, final LoanTransactionDTO loanTransactionDTO,
            final Office office) {
        final CustomLoanDTO loanDTO = (loanDTOSuper instanceof CustomLoanDTO) ? (CustomLoanDTO) loanDTOSuper : null;

        if (loanDTO != null && loanDTO.isFactorRateEnabled()) {
            createFactorRateAccrualEntries(loanDTO, loanTransactionDTO, office);
        } else if (loanDTO != null && locAccountingHelper.isFactoringLocLoan(loanDTO.getLoanId())) {
            createFactoringAccrualEntries(loanDTO, loanTransactionDTO, office);
        } else if (loanDTO != null && loanDTO.isLocReceivable() && loanDTO.isPeriodicAccrualBasedAccountingEnabled()) {
            // For LOC receivable periodic loans, unwind deferred income instead of creating new receivables
            unwindDeferredIncomeForAccrual(loanDTO, loanTransactionDTO, office);
        } else {
            // For non-LOC loans, delegate to parent's standard accrual logic
            super.createJournalEntriesForAccruals(loanDTOSuper, loanTransactionDTO, office);
        }
    }

    /**
     * Factor rate fee is recognised at disbursement as a receivable against deferred income. Each accrual releases
     * deferred income to processing-fee income. It does not raise a second fee receivable.
     */
    private void createFactorRateAccrualEntries(final CustomLoanDTO loanDTO, final LoanTransactionDTO loanTransactionDTO,
            final Office office) {
        final Long loanProductId = loanDTO.getLoanProductId();
        final Long loanId = loanDTO.getLoanId();
        final String currencyCode = loanDTO.getCurrencyCode();
        final String transactionId = loanTransactionDTO.getTransactionId();
        final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();
        final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();
        final boolean adjustment = loanTransactionDTO.getTransactionType().isAccrualAdjustment();

        final BigDecimal interestAmount = loanTransactionDTO.getInterest();
        if (interestAmount != null && interestAmount.compareTo(BigDecimal.ZERO) > 0) {
            if (adjustment) {
                this.helper.createJournalEntriesForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.INTEREST_ON_LOANS.getValue(),
                        AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, interestAmount);
            } else {
                this.helper.createJournalEntriesForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(),
                        AccountingConstants.AccrualAccountsForLoan.INTEREST_ON_LOANS.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, interestAmount);
            }
        }

        final BigDecimal feesAmount = loanTransactionDTO.getFees();
        if (feesAmount != null && feesAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount deferredFee = locAccountingHelper.getFactorRateDeferredFeeGLAccount();
            final GLAccount feeIncome = locAccountingHelper.getFactorRateFeeIncomeGLAccount();
            if (deferredFee != null && feeIncome != null) {
                if (adjustment) {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feesAmount,
                            feeIncome);
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feesAmount,
                            deferredFee);
                } else {
                    this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feesAmount,
                            deferredFee);
                    this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feesAmount,
                            feeIncome);
                }
            } else {
                log.warn("Factor rate deferred fee {} or income {} is missing. Falling back to standard fee accrual for loan {}",
                        LOCAccountingHelper.FACTOR_RATE_DEFERRED_FEE_GL_CODE, LOCAccountingHelper.FACTOR_RATE_FEE_INCOME_GL_CODE, loanId);
                if (adjustment) {
                    this.helper.createJournalEntriesForLoan(office, currencyCode,
                            AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(),
                            AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, feesAmount);
                } else {
                    this.helper.createJournalEntriesForLoan(office, currencyCode,
                            AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(),
                            AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(), loanProductId, paymentTypeId, loanId,
                            transactionId, transactionDate, feesAmount);
                }
            }
        }

        final BigDecimal penaltiesAmount = loanTransactionDTO.getPenalties();
        if (penaltiesAmount != null && penaltiesAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount feeIncome = locAccountingHelper.getFactorRateFeeIncomeGLAccount();
            if (adjustment) {
                this.helper.createJournalEntriesForLoanCharges(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_PENALTIES.getValue(),
                        AccountingConstants.AccrualAccountsForLoan.PENALTIES_RECEIVABLE.getValue(), loanProductId, loanId, transactionId,
                        transactionDate, penaltiesAmount, loanTransactionDTO.getPenaltyPayments());
            } else if (feeIncome != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                        AccountingConstants.AccrualAccountsForLoan.PENALTIES_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId,
                        transactionId, transactionDate, penaltiesAmount);
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, penaltiesAmount,
                        feeIncome);
            }
        }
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
            log.warn("GL {} not found. Factor rate disbursement for loan {} falls back to LIABILITY_TRANSFER",
                    LOCAccountingHelper.FACTOR_RATE_PAYABLE_GL_CODE, loanId);
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, payableAmount);
        }

        final BigDecimal feeAmount = loanDTO.getFactorRateFeeAmount();
        if (feeAmount != null && feeAmount.compareTo(BigDecimal.ZERO) > 0) {
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, feeAmount);
            final GLAccount deferredFee = locAccountingHelper.getFactorRateDeferredFeeGLAccount();
            if (deferredFee != null) {
                this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, feeAmount,
                        deferredFee);
            } else {
                log.warn("GL {} not found. Factor rate fee for loan {} was debited to fees receivable without a deferred-income credit",
                        LOCAccountingHelper.FACTOR_RATE_DEFERRED_FEE_GL_CODE, loanId);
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

    /**
     * Unwinds deferred income for periodic accruals on LOC receivable loans. DR Deferred Income -> CR Interest On Loans
     * (no new receivable created)
     */
    private void unwindDeferredIncomeForAccrual(final CustomLoanDTO loanDTO, final LoanTransactionDTO loanTransactionDTO,
            final Office office) {
        final Long loanProductId = loanDTO.getLoanProductId();
        final Long loanId = loanDTO.getLoanId();
        final String currencyCode = loanDTO.getCurrencyCode();
        final String transactionId = loanTransactionDTO.getTransactionId();
        final LocalDate transactionDate = loanTransactionDTO.getTransactionDate();
        final Long paymentTypeId = loanTransactionDTO.getPaymentTypeId();

        // Get period interest amount
        BigDecimal periodInterest = loanTransactionDTO.getInterest();

        if (MathUtil.isGreaterThanZero(periodInterest)) {
            // DR Deferred Income (reduce liability)
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.AccrualAccountsForLoan.DEFERRED_INCOME.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, periodInterest);

            // CR Interest On Loans (recognize income)
            creditInterestIncome(loanDTO, office, currencyCode, loanProductId, paymentTypeId, loanId, transactionId, transactionDate,
                    periodInterest);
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
            log.warn("GL {} not found. Factoring disbursement for loan {} falls back to product loan portfolio",
                    LOCAccountingHelper.FACTORING_LOAN_RECEIVABLE_GL_CODE, loanId);
        }
        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                AccountingConstants.AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                transactionDate, amount);
    }

    private GLAccount loanPortfolioAccount(final LoanDTO loanDTO, final Long loanProductId, final Long paymentTypeId) {
        if (locAccountingHelper.isFactoringLocLoan(loanDTO.getLoanId())) {
            final GLAccount factoringReceivable = locAccountingHelper.getFactoringLoanReceivableGLAccount();
            if (factoringReceivable != null) {
                return factoringReceivable;
            }
        }
        return this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                AccountingConstants.AccrualAccountsForLoan.LOAN_PORTFOLIO.getValue(), paymentTypeId);
    }

    private void debitFeesReceivable(final CustomLoanDTO loanDTO, final Office office, final String currencyCode, final Long loanProductId,
            final Long paymentTypeId, final Long loanId, final String transactionId, final LocalDate transactionDate,
            final BigDecimal amount) {
        this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                transactionDate, amount);
    }

    private GLAccount feesReceivableAccount(final LoanDTO loanDTO, final Long loanProductId, final Long paymentTypeId) {
        return this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                AccountingConstants.AccrualAccountsForLoan.FEES_RECEIVABLE.getValue(), paymentTypeId);
    }

    private void creditFeeIncome(final CustomLoanDTO loanDTO, final Office office, final String currencyCode, final Long loanProductId,
            final Long paymentTypeId, final Long loanId, final String transactionId, final LocalDate transactionDate,
            final BigDecimal amount) {
        this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                AccountingConstants.AccrualAccountsForLoan.INCOME_FROM_FEES.getValue(), loanProductId, paymentTypeId, loanId, transactionId,
                transactionDate, amount);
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
        this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                AccountingConstants.AccrualAccountsForLoan.INTEREST_ON_LOANS.getValue(), loanProductId, paymentTypeId, loanId,
                transactionId, transactionDate, amount);
    }

    private GLAccount factoringOverpaymentAccount(final Long loanId) {
        if (!locAccountingHelper.isFactoringLocLoan(loanId)) {
            return null;
        }
        return locAccountingHelper.getFactoringPayableGLAccount();
    }

    private GLAccount resolveInterestReceivableAccount(final LoanDTO loanDTO, final Long loanProductId, final Long paymentTypeId) {
        if (locAccountingHelper.isFactoringLocLoan(loanDTO.getLoanId())) {
            final GLAccount factoringInterestReceivable = locAccountingHelper.getFactoringInterestReceivableGLAccount();
            if (factoringInterestReceivable != null) {
                return factoringInterestReceivable;
            }
        }
        return this.helper.getLinkedGLAccountForLoanProduct(loanProductId,
                AccountingConstants.AccrualAccountsForLoan.INTEREST_RECEIVABLE.getValue(), paymentTypeId);
    }

    private void createFactoringAccrualEntries(final CustomLoanDTO loanDTO, final LoanTransactionDTO loanTransactionDTO,
            final Office office) {
        final BigDecimal interestAmount = loanTransactionDTO.getInterest();
        if (interestAmount == null || interestAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        final GLAccount interestReceivable = locAccountingHelper.getFactoringInterestReceivableGLAccount();
        final GLAccount interestIncome = locAccountingHelper.getFactoringInterestIncomeGLAccount();
        if (interestReceivable == null || interestIncome == null) {
            log.warn("Factoring interest GL {} or {} not found. Falling back to standard accrual for loan {}",
                    LOCAccountingHelper.FACTORING_INTEREST_RECEIVABLE_GL_CODE, LOCAccountingHelper.FACTORING_INTEREST_INCOME_GL_CODE,
                    loanDTO.getLoanId());
            super.createJournalEntriesForAccruals(loanDTO, loanTransactionDTO, office);
            return;
        }
        final boolean adjustment = loanTransactionDTO.getTransactionType().isAccrualAdjustment();
        if (adjustment) {
            this.helper.createDebitJournalEntryForLoan(office, loanDTO.getCurrencyCode(), loanDTO.getLoanId(),
                    loanTransactionDTO.getTransactionId(), loanTransactionDTO.getTransactionDate(), interestAmount, interestIncome);
            this.helper.createCreditJournalEntryForLoan(office, loanDTO.getCurrencyCode(), loanDTO.getLoanId(),
                    loanTransactionDTO.getTransactionId(), loanTransactionDTO.getTransactionDate(), interestAmount, interestReceivable);
        } else {
            this.helper.createDebitJournalEntryForLoan(office, loanDTO.getCurrencyCode(), loanDTO.getLoanId(),
                    loanTransactionDTO.getTransactionId(), loanTransactionDTO.getTransactionDate(), interestAmount, interestReceivable);
            this.helper.createCreditJournalEntryForLoan(office, loanDTO.getCurrencyCode(), loanDTO.getLoanId(),
                    loanTransactionDTO.getTransactionId(), loanTransactionDTO.getTransactionDate(), interestAmount, interestIncome);
        }
    }

    private void creditFactoringPayable(final CustomLoanDTO loanDTO, final Office office, final String currencyCode,
            final Long loanProductId, final Long paymentTypeId, final Long loanId, final String transactionId,
            final LocalDate transactionDate) {
        final GLAccount payable = locAccountingHelper.getFactoringPayableGLAccount();
        if (payable != null) {
            this.helper.createCreditJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate,
                    loanDTO.getNetDisbursalAmount(), payable);
            log.info("Factoring LOC disbursement credited GL {} for loan {}", LOCAccountingHelper.FACTORING_PAYABLE_GL_CODE, loanId);
        } else {
            log.warn("GL {} not found, falling back to LIABILITY_TRANSFER for Factoring loan {}",
                    LOCAccountingHelper.FACTORING_PAYABLE_GL_CODE, loanId);
            this.helper.createCreditJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, loanDTO.getNetDisbursalAmount());
        }
    }

    private void debitFactoringClearing(final Office office, final String currencyCode, final Long loanProductId, final Long paymentTypeId,
            final Long loanId, final String transactionId, final LocalDate transactionDate, final BigDecimal amount,
            final boolean writeOff) {
        BigDecimal cashMarginAmount = BigDecimal.ZERO;
        if (!writeOff && locAccountingHelper.isFactoringLoanFullySettled(loanId)
                && !locAccountingHelper.hasOtherActiveFactoringLoansOnSameLoc(loanId)) {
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
                log.info("Factoring LOC repayment debited GL {} for loan {}", LOCAccountingHelper.FACTORING_CLEARING_GL_CODE, loanId);
            }
        } else {
            log.warn("GL {} not found, falling back to LIABILITY_TRANSFER for Factoring loan {}",
                    LOCAccountingHelper.FACTORING_CLEARING_GL_CODE, loanId);
            this.helper.createDebitJournalEntryForLoan(office, currencyCode,
                    AccountingConstants.FinancialActivity.LIABILITY_TRANSFER.getValue(), loanProductId, paymentTypeId, loanId,
                    transactionId, transactionDate, clearingAmount.compareTo(BigDecimal.ZERO) > 0 ? clearingAmount : amount);
        }
        if (cashMarginAmount.compareTo(BigDecimal.ZERO) > 0) {
            final GLAccount cashMargin = locAccountingHelper.getFactoringCashMarginGLAccount();
            if (cashMargin != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, cashMarginAmount,
                        cashMargin);
                log.info("Factoring LOC closure released GL {} for loan {}", LOCAccountingHelper.FACTORING_CASH_MARGIN_GL_CODE, loanId);
            } else if (clearing != null) {
                this.helper.createDebitJournalEntryForLoan(office, currencyCode, loanId, transactionId, transactionDate, cashMarginAmount,
                        clearing);
            }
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
            log.debug("CustomAccrualBasedAccountingProcessorForLoan: Error checking foreclosure charge: {}", e.getMessage());
        }
        return false;
    }
}
