package com.crediblex.fineract.portfolio.savings.collection;

import com.crediblex.fineract.portfolio.savings.collection.SharedCollectionLedger.EntryType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrencyRepositoryWrapper;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.savings.SavingsTransactionBooleanValues;
import org.apache.fineract.portfolio.savings.domain.DepositAccountOnHoldTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountDomainServiceJpa;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepositoryWrapper;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the reserve ledger in step with every deposit and withdrawal on a shared collection account. Accounts that are
 * not registered as shared go straight to the core behaviour.
 */
@Service
@Primary
public class SharedCollectionSavingsDomainService extends SavingsAccountDomainServiceJpa {

    private final SharedCollectionLedger ledger;

    public SharedCollectionSavingsDomainService(final SavingsAccountRepositoryWrapper savingsAccountRepository,
            final SavingsAccountTransactionRepository savingsAccountTransactionRepository,
            final ApplicationCurrencyRepositoryWrapper applicationCurrencyRepositoryWrapper,
            final JournalEntryWritePlatformService journalEntryWritePlatformService,
            final ConfigurationDomainService configurationDomainService, final PlatformSecurityContext context,
            final DepositAccountOnHoldTransactionRepository depositAccountOnHoldTransactionRepository,
            final BusinessEventNotifierService businessEventNotifierService, final SharedCollectionLedger ledger) {
        super(savingsAccountRepository, savingsAccountTransactionRepository, applicationCurrencyRepositoryWrapper,
                journalEntryWritePlatformService, configurationDomainService, context, depositAccountOnHoldTransactionRepository,
                businessEventNotifierService);
        this.ledger = ledger;
    }

    @Transactional
    @Override
    public SavingsAccountTransaction handleWithdrawal(final SavingsAccount account, final DateTimeFormatter fmt,
            final LocalDate transactionDate, final BigDecimal transactionAmount, final PaymentDetail paymentDetail,
            final SavingsTransactionBooleanValues transactionBooleanValues, final boolean backdatedTxnsAllowedTill) {
        final boolean shared = this.ledger.lockIfShared(account.getId());
        final SavingsAccountTransaction withdrawal = super.handleWithdrawal(account, fmt, transactionDate, transactionAmount, paymentDetail,
                transactionBooleanValues, backdatedTxnsAllowedTill);
        if (shared) {
            settle(account.getId(), transactionAmount.negate(), transactionDate, EntryType.WITHDRAWAL, withdrawal.getId());
        }
        return withdrawal;
    }

    @Transactional
    @Override
    public SavingsAccountTransaction handleDeposit(final SavingsAccount account, final DateTimeFormatter fmt,
            final LocalDate transactionDate, final BigDecimal transactionAmount, final PaymentDetail paymentDetail,
            final boolean isAccountTransfer, final boolean isRegularTransaction, final boolean backdatedTxnsAllowedTill) {
        final boolean shared = this.ledger.lockIfShared(account.getId());
        final SavingsAccountTransaction deposit = super.handleDeposit(account, fmt, transactionDate, transactionAmount, paymentDetail,
                isAccountTransfer, isRegularTransaction, backdatedTxnsAllowedTill);
        if (shared) {
            settle(account.getId(), transactionAmount, transactionDate, EntryType.DEPOSIT, deposit.getId());
        }
        return deposit;
    }

    private void settle(final Long savingsId, final BigDecimal signedAmount, final LocalDate date, final EntryType type,
            final Long transactionId) {
        final Long loanId = SharedCollectionLoanContext.currentLoanId();
        if (loanId != null) {
            this.ledger.record(savingsId, loanId, signedAmount, date, type, transactionId, null, null);
        }
        this.ledger.assertCovered(savingsId);
    }
}
