package com.crediblex.fineract.portfolio.loc.collection;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Stops a drawdown from using the shared account of another LOC or buyer. Call after the loan's links are flushed. */
@Service
@RequiredArgsConstructor
public class SharedCollectionLinkValidator {

    private static final String LINK_SQL = """
            SELECT loc.shared_collection_enabled AS enabled, loc.product_type, p.line_of_credit_id AS loan_loc,
                   ca.id AS collection_id, ca.line_of_credit_id AS account_loc, ca.approved_buyer_id AS account_buyer,
                   (SELECT COUNT(*) FROM m_loan_approver_buyers_suppliers b WHERE b.loan_id = a.loan_account_id) AS buyers,
                   (SELECT COUNT(*) FROM m_loan_approver_buyers_suppliers b
                    WHERE b.loan_id = a.loan_account_id AND b.buyer_supplier_id = ca.approved_buyer_id) AS matching_buyers
            FROM m_portfolio_account_associations a
            LEFT JOIN m_loan_line_of_credit_params p ON p.loan_id = a.loan_account_id
            LEFT JOIN m_line_of_credit loc ON loc.id = p.line_of_credit_id
            LEFT JOIN m_loc_collection_account ca ON ca.savings_account_id = a.linked_savings_account_id
            WHERE a.loan_account_id = ? AND a.association_type_enum = 1
            """;

    private final JdbcTemplate jdbcTemplate;

    public void validateNewDrawdown(final Long loanId) {
        validate(loanId, true);
    }

    /** Existing drawdowns may keep their own account after the LOC is switched to shared collection. */
    public void validateModifiedDrawdown(final Long loanId) {
        validate(loanId, false);
    }

    private void validate(final Long loanId, final boolean requireShared) {
        final List<Map<String, Object>> links = this.jdbcTemplate.queryForList(LINK_SQL, loanId);
        for (final Map<String, Object> link : links) {
            if (link.get("collection_id") == null) {
                if (requireShared && Boolean.TRUE.equals(link.get("enabled"))) {
                    throw rule("shared.account.required", "This line of credit uses shared collection accounts. Link the drawdown to"
                            + " the shared account of its " + ("PAYABLE".equals(link.get("product_type")) ? "line of credit." : "buyer."),
                            loanId);
                }
                continue;
            }
            if (!link.get("account_loc").equals(link.get("loan_loc"))) {
                throw rule("wrong.line.of.credit", "The linked shared account belongs to another line of credit.", loanId);
            }
            final boolean perBuyer = link.get("account_buyer") != null;
            if (perBuyer && (count(link, "buyers") != 1 || count(link, "matching_buyers") != 1)) {
                throw rule("wrong.buyer", "The linked shared account belongs to another buyer. A drawdown must have exactly one buyer"
                        + " and use that buyer's account.", loanId);
            }
        }
    }

    public boolean buyerHasCollectionAccount(final Long buyerId) {
        final Integer count = this.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM m_loc_collection_account WHERE approved_buyer_id = ?",
                Integer.class, buyerId);
        return count != null && count > 0;
    }

    private static long count(final Map<String, Object> row, final String column) {
        return ((Number) row.get(column)).longValue();
    }

    private static GeneralPlatformDomainRuleException rule(final String code, final String message, final Long loanId) {
        return new GeneralPlatformDomainRuleException("error.msg.loc.collection.link." + code, message, loanId);
    }
}
