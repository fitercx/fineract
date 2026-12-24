package com.crediblex.fineract.portfolio.savings.collection;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Per-loan reserves inside a shared collection account. Callers lock the account first, write, then call
 * {@link #assertCovered(Long)} in the same transaction; a failed check rolls the whole movement back.
 */
@Service
@RequiredArgsConstructor
public class SharedCollectionLedger {

    public enum EntryType {
        DEPOSIT, WITHDRAWAL, ALLOCATE, RELEASE
    }

    private static final String LOCK_SQL = "SELECT id FROM m_loc_collection_account WHERE savings_account_id = ? FOR UPDATE";

    private static final String IS_SHARED_SQL = "SELECT COUNT(*) FROM m_loc_collection_account WHERE savings_account_id = ?";

    private static final String INSERT_SQL = """
            INSERT INTO m_loc_collection_reserve
                (savings_account_id, loan_id, amount, value_date, entry_type, savings_transaction_id, request_key, created_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String REVERSE_SQL = """
            UPDATE m_loc_collection_reserve SET is_reversed = true
            WHERE savings_account_id = ? AND savings_transaction_id = ? AND is_reversed = false
            """;

    private static final String LOAN_RESERVE_SQL = """
            SELECT COALESCE(SUM(amount), 0) FROM m_loc_collection_reserve
            WHERE savings_account_id = ? AND loan_id = ? AND is_reversed = false
            """;

    // Lowest day-end reserve of each loan. Checking every later day keeps backdated movements honest.
    private static final String OVERDRAWN_LOANS_SQL = """
            SELECT DISTINCT loan_id FROM (
                SELECT loan_id, SUM(SUM(amount)) OVER (PARTITION BY loan_id ORDER BY value_date) AS running
                FROM m_loc_collection_reserve
                WHERE savings_account_id = ? AND is_reversed = false
                GROUP BY loan_id, value_date
            ) r WHERE running < 0 ORDER BY loan_id
            """;

    // Credits: deposit, interest, dividend. Debits: withdrawal, fees, charges, overdraft interest, tax, escheat.
    private static final String LOWEST_UNALLOCATED_SQL = """
            SELECT COALESCE(MIN(running), 0) FROM (
                SELECT SUM(SUM(delta)) OVER (ORDER BY day) AS running FROM (
                    SELECT transaction_date AS day,
                           CASE WHEN transaction_type_enum IN (1, 3, 8) THEN amount
                                WHEN transaction_type_enum IN (2, 4, 5, 7, 17, 18, 19) THEN -amount
                                ELSE 0 END AS delta
                    FROM m_savings_account_transaction
                    WHERE savings_account_id = ? AND is_reversed = false
                    UNION ALL
                    SELECT value_date, -amount FROM m_loc_collection_reserve
                    WHERE savings_account_id = ? AND is_reversed = false
                ) movements GROUP BY day
            ) days
            """;

    private final JdbcTemplate jdbcTemplate;

    public boolean isShared(final Long savingsAccountId) {
        if (savingsAccountId == null) {
            return false;
        }
        final Integer count = this.jdbcTemplate.queryForObject(IS_SHARED_SQL, Integer.class, savingsAccountId);
        return count != null && count > 0;
    }

    /** Serialises every movement on one shared account. Returns false when the account is not shared. */
    public boolean lockIfShared(final Long savingsAccountId) {
        return savingsAccountId != null && !this.jdbcTemplate.queryForList(LOCK_SQL, Long.class, savingsAccountId).isEmpty();
    }

    public BigDecimal reservedForLoan(final Long savingsAccountId, final Long loanId) {
        final BigDecimal reserved = this.jdbcTemplate.queryForObject(LOAN_RESERVE_SQL, BigDecimal.class, savingsAccountId, loanId);
        return reserved == null ? BigDecimal.ZERO : reserved;
    }

    /** What one loan may spend: its reserve on a shared account, otherwise the balance the caller already has. */
    public BigDecimal spendableForLoan(final Long savingsAccountId, final Long loanId, final BigDecimal accountBalance) {
        return isShared(savingsAccountId) ? reservedForLoan(savingsAccountId, loanId).min(accountBalance) : accountBalance;
    }

    public void record(final Long savingsAccountId, final Long loanId, final BigDecimal signedAmount, final LocalDate valueDate,
            final EntryType type, final Long savingsTransactionId, final String requestKey, final Long userId) {
        this.jdbcTemplate.update(INSERT_SQL, savingsAccountId, loanId, signedAmount, valueDate, type.name(), savingsTransactionId,
                requestKey, userId);
    }

    public void reverseForSavingsTransaction(final Long savingsAccountId, final Long savingsTransactionId) {
        this.jdbcTemplate.update(REVERSE_SQL, savingsAccountId, savingsTransactionId);
    }

    public void assertCovered(final Long savingsAccountId) {
        final List<Long> overdrawn = this.jdbcTemplate.queryForList(OVERDRAWN_LOANS_SQL, Long.class, savingsAccountId);
        if (!overdrawn.isEmpty()) {
            throw new GeneralPlatformDomainRuleException(
                    "error.msg.loc.collection.loan.reserve.insufficient", "Not enough money is reserved for loan(s) " + overdrawn
                            + " in shared account " + savingsAccountId + " on the value date. Allocate the money to the loan first.",
                    savingsAccountId, overdrawn);
        }
        final BigDecimal lowest = this.jdbcTemplate.queryForObject(LOWEST_UNALLOCATED_SQL, BigDecimal.class, savingsAccountId,
                savingsAccountId);
        if (lowest != null && lowest.signum() < 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loc.collection.unallocated.insufficient",
                    "Not enough unallocated money in shared account " + savingsAccountId
                            + " on the value date. The rest is reserved for other loans.",
                    savingsAccountId, lowest);
        }
    }
}
