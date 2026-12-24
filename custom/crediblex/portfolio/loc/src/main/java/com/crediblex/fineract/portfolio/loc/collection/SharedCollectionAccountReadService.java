package com.crediblex.fineract.portfolio.loc.collection;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.domain.JdbcSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Balances of the shared collection accounts on one LOC: total, unallocated, and reserved per drawdown. */
@Service
@RequiredArgsConstructor
public class SharedCollectionAccountReadService {

    public record LoanReserve(Long loanId, String loanAccountNo, String invoiceNo, Integer loanStatusId, LocalDate nextDueDate,
            BigDecimal totalOutstanding, BigDecimal reserved) {
    }

    public record CollectionAccount(Long savingsAccountId, String savingsAccountNo, Long approvedBuyerId, String approvedBuyerName,
            BigDecimal balance, BigDecimal reserved, BigDecimal unallocated, List<LoanReserve> loans) {
    }

    public record CollectionSummary(Long lineOfCreditId, boolean sharedCollectionEnabled, List<CollectionAccount> accounts) {
    }

    private static final String ACCOUNTS_SQL = """
            SELECT ca.savings_account_id, s.account_no, ca.approved_buyer_id, ab.name AS buyer_name,
                   COALESCE(s.account_balance_derived, 0) AS balance,
                   COALESCE((SELECT SUM(r.amount) FROM m_loc_collection_reserve r
                             WHERE r.savings_account_id = ca.savings_account_id AND r.is_reversed = false), 0) AS reserved
            FROM m_loc_collection_account ca
            JOIN m_line_of_credit loc ON loc.id = ca.line_of_credit_id
            JOIN m_savings_account s ON s.id = ca.savings_account_id
            LEFT JOIN m_line_of_credit_approved_buyers ab ON ab.id = ca.approved_buyer_id
            WHERE ca.line_of_credit_id = ? AND loc.client_id = ?
            ORDER BY ab.name, ca.id
            """;

    // Oldest due first, the order the Allocate screen suggests.
    private static final String LOANS_SQL = """
            SELECT l.id, l.account_no, p.invoice_no, l.loan_status_id, COALESCE(l.total_outstanding_derived, 0) AS outstanding,
                   (SELECT MIN(rs.duedate) FROM m_loan_repayment_schedule rs
                    WHERE rs.loan_id = l.id AND rs.completed_derived = false) AS next_due,
                   COALESCE((SELECT SUM(r.amount) FROM m_loc_collection_reserve r
                             WHERE r.savings_account_id = a.linked_savings_account_id AND r.loan_id = l.id
                               AND r.is_reversed = false), 0) AS reserved
            FROM m_portfolio_account_associations a
            JOIN m_loan l ON l.id = a.loan_account_id
            LEFT JOIN m_loan_line_of_credit_params p ON p.loan_id = l.id
            WHERE a.linked_savings_account_id = ? AND a.association_type_enum = 1
            ORDER BY next_due NULLS LAST, l.id
            """;

    private final JdbcTemplate jdbcTemplate;

    public CollectionSummary retrieve(final Long clientId, final Long lineOfCreditId) {
        final Boolean enabled = this.jdbcTemplate.queryForObject(
                "SELECT COALESCE(BOOL_OR(shared_collection_enabled), false) FROM m_line_of_credit WHERE id = ? AND client_id = ?",
                Boolean.class, lineOfCreditId, clientId);
        final List<CollectionAccount> accounts = this.jdbcTemplate.query(ACCOUNTS_SQL, (rs, row) -> {
            final Long savingsId = rs.getLong("savings_account_id");
            final BigDecimal balance = rs.getBigDecimal("balance");
            final BigDecimal reserved = rs.getBigDecimal("reserved");
            return new CollectionAccount(savingsId, rs.getString("account_no"), JdbcSupport.getLong(rs, "approved_buyer_id"),
                    rs.getString("buyer_name"), balance, reserved, balance.subtract(reserved), retrieveLoans(savingsId));
        }, lineOfCreditId, clientId);
        return new CollectionSummary(lineOfCreditId, Boolean.TRUE.equals(enabled), accounts);
    }

    private List<LoanReserve> retrieveLoans(final Long savingsId) {
        return this.jdbcTemplate.query(LOANS_SQL,
                (rs, row) -> new LoanReserve(rs.getLong("id"), rs.getString("account_no"), rs.getString("invoice_no"),
                        rs.getInt("loan_status_id"), JdbcSupport.getLocalDate(rs, "next_due"), rs.getBigDecimal("outstanding"),
                        rs.getBigDecimal("reserved")),
                savingsId);
    }
}
