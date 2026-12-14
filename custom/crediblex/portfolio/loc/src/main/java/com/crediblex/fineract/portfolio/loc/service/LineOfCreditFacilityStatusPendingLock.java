package com.crediblex.fineract.portfolio.loc.service;

import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditNotFoundException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * One pending slot per facility. The maker-checker transaction rolls back before the awaiting command row is committed,
 * so {@link #reserve} and {@link #attach} commit in their own transaction. {@link #release} joins the caller's
 * transaction, so a failed approve, reject, or withdraw keeps the slot.
 */
@Service
@RequiredArgsConstructor
public class LineOfCreditFacilityStatusPendingLock {

    static final String ACTION = "CHANGEFACILITYSTATUS";
    static final String ENTITY = "LINE_OF_CREDIT";
    static final int AWAITING_APPROVAL = 2;

    private final LineOfCreditRepositoryWrapper lineOfCreditRepository;
    private final JdbcTemplate jdbcTemplate;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserve(final Long clientId, final Long lineOfCreditId) {
        assertClient(clientId, lineOfCreditId);
        final List<Map<String, Object>> rows = this.jdbcTemplate.queryForList("""
                SELECT command_id FROM m_loc_facility_status_guard
                WHERE line_of_credit_id = ?
                FOR UPDATE
                """, lineOfCreditId);
        if (!rows.isEmpty()) {
            final Long commandId = commandId(rows.get(0).get("command_id"));
            if (LineOfCreditExpiryPendingLock.slotIsHeld(commandId, commandId != null && commandAwaiting(commandId, lineOfCreditId))) {
                throw pending();
            }
            this.jdbcTemplate.update("DELETE FROM m_loc_facility_status_guard WHERE line_of_credit_id = ?", lineOfCreditId);
        }
        if (awaitingCount(lineOfCreditId) > 0) {
            throw pending();
        }
        try {
            this.jdbcTemplate.update("INSERT INTO m_loc_facility_status_guard (line_of_credit_id, command_id) VALUES (?, NULL)",
                    lineOfCreditId);
        } catch (DataIntegrityViolationException ex) {
            throw pending(ex);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void attach(final Long lineOfCreditId, final Long commandId) {
        if (commandId == null) {
            return;
        }
        this.jdbcTemplate.update("UPDATE m_loc_facility_status_guard SET command_id = ? WHERE line_of_credit_id = ?", commandId,
                lineOfCreditId);
    }

    @Transactional
    public void release(final Long lineOfCreditId) {
        this.jdbcTemplate.update("DELETE FROM m_loc_facility_status_guard WHERE line_of_credit_id = ?", lineOfCreditId);
    }

    private boolean commandAwaiting(final Long commandId, final Long lineOfCreditId) {
        final Integer count = this.jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM m_portfolio_command_source
                WHERE id = ? AND action_name = ? AND entity_name = ? AND resource_id = ? AND status = ?
                """, Integer.class, commandId, ACTION, ENTITY, lineOfCreditId, AWAITING_APPROVAL);
        return count != null && count > 0;
    }

    private int awaitingCount(final Long lineOfCreditId) {
        final Integer count = this.jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM m_portfolio_command_source
                WHERE action_name = ? AND entity_name = ? AND resource_id = ? AND status = ?
                """, Integer.class, ACTION, ENTITY, lineOfCreditId, AWAITING_APPROVAL);
        return count == null ? 0 : count;
    }

    private void assertClient(final Long clientId, final Long lineOfCreditId) {
        final LineOfCredit lineOfCredit = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        if (lineOfCredit.getClient() == null || !clientId.equals(lineOfCredit.getClient().getId())) {
            throw new LineOfCreditNotFoundException(lineOfCredit.getId());
        }
    }

    private static Long commandId(final Object value) {
        if (value == null) {
            return null;
        }
        return ((Number) value).longValue();
    }

    private static PlatformApiDataValidationException pending() {
        return pending(null);
    }

    private static PlatformApiDataValidationException pending(final Throwable cause) {
        return new PlatformApiDataValidationException(List.of(ApiParameterError.parameterError("validation.msg.loc.status.pending",
                LineOfCreditFacilityStatusRules.PENDING_MESSAGE, "targetStatus")), cause);
    }
}
