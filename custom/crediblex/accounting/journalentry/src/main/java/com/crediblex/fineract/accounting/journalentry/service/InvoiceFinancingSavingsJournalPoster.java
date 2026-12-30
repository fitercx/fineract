package com.crediblex.fineract.accounting.journalentry.service;

import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.data.SavingsDTO;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.office.domain.Office;

/**
 * Posts the savings-side journal entries of Invoice Financing LOCs. Shared by the cash and accrual savings processors
 * so both book the same accounts.
 */
@Slf4j
@RequiredArgsConstructor
class InvoiceFinancingSavingsJournalPoster {

    private final AccountingProcessorHelper helper;
    private final GLAccountRepository glAccountRepository;
    private final LOCAccountingHelper locAccountingHelper;

    /**
     * @return true when the transaction was an Invoice Financing one and its entries were posted; false when the caller
     *         must handle it
     */
    boolean post(final SavingsDTO savings, final SavingsTransactionDTO transaction, final Office office) {
        final boolean deposit = transaction.getTransactionType().isDeposit();
        // Account transfers (disbursement to savings, repayment from savings) are booked on the loan side
        if (transaction.isAccountTransfer() || !(deposit || transaction.getTransactionType().isWithdrawal())) {
            return false;
        }
        final Optional<InvoiceFinancingSavingsEvent> event = locAccountingHelper.resolveInvoiceFinancingSavingsEvent(savings.getSavingsId(),
                savings.getSavingsProductId(), transaction.getPaymentTypeId(), deposit);
        if (event.isEmpty()) {
            return false;
        }

        final boolean reversal = transaction.isReversed();
        final GLAccount debit = requireGlAccount(reversal ? event.get().getCreditGlCode() : event.get().getDebitGlCode(), savings);
        final GLAccount credit = requireGlAccount(reversal ? event.get().getDebitGlCode() : event.get().getCreditGlCode(), savings);
        this.helper.createDebitJournalEntryForSavings(office, savings.getCurrencyCode(), debit, savings.getSavingsId(),
                transaction.getTransactionId(), transaction.getTransactionDate(), transaction.getAmount());
        this.helper.createCreditJournalEntryForSavings(office, savings.getCurrencyCode(), credit, savings.getSavingsId(),
                transaction.getTransactionId(), transaction.getTransactionDate(), transaction.getAmount());
        log.info("Invoice Financing {} on savings {} transaction {} posted, reversal: {}", event.get(), savings.getSavingsId(),
                transaction.getTransactionId(), reversal);
        return true;
    }

    private GLAccount requireGlAccount(final String glCode, final SavingsDTO savings) {
        return glAccountRepository.findOneByGlCode(glCode)
                .orElseThrow(() -> new GeneralPlatformDomainRuleException(
                        "error.msg.savings.invoice.financing.gl.missing", "GL account " + glCode
                                + " is not configured; cannot post Invoice Financing entries for savings account " + savings.getSavingsId(),
                        savings.getSavingsId(), glCode));
    }
}
