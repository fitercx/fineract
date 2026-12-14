package com.crediblex.fineract.portfolio.loc.service;

import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditBlockedException;
import java.math.BigDecimal;
import java.util.List;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;

/**
 * Status transitions for LMS-177. Blocking does not change the approved limit, the AECB amount, or utilization. The
 * stored available balance keeps tracking approved limit minus utilization so the ledger stays consistent and an
 * unblock can show that headroom again. The API, Avro payload, and LOC Expanded Data Report show 0 while blocked. SQL
 * readers should use {@code v_line_of_credit_displayed_balance.displayed_available_balance}.
 */
public final class LineOfCreditFacilityStatusRules {

    public static final int MAX_REASON_LENGTH = 1000;
    public static final String PENDING_MESSAGE = "A facility status change is already awaiting checker approval.";

    private LineOfCreditFacilityStatusRules() {}

    public static void assertReason(final String reason) {
        if (StringUtils.isBlank(reason)) {
            throw validation("validation.msg.loc.status.reason.required", "A reason is required.", "reason");
        }
        if (reason.length() > MAX_REASON_LENGTH) {
            throw validation("validation.msg.loc.status.reason.too.long", "Reason cannot be longer than 1000 characters.", "reason");
        }
    }

    public static void assertTransition(final LocStatus current, final LocStatus target) {
        if (target == LocStatus.BLOCKED && current == LocStatus.ACTIVE) {
            return;
        }
        if (target == LocStatus.ACTIVE && current == LocStatus.BLOCKED) {
            return;
        }
        throw validation("validation.msg.loc.status.transition",
                "A facility can be blocked only from Active, and unblocked only back to Active.", "targetStatus");
    }

    /**
     * Applies the status only. Approved limit, approved facility amount, utilization, and the stored available balance
     * stay as they are.
     */
    public static void apply(final LineOfCredit lineOfCredit, final LocStatus target) {
        assertTransition(lineOfCredit.getStatus(), target);
        lineOfCredit.setStatus(target);
    }

    public static BigDecimal displayedAvailableBalance(final String activationStatus, final BigDecimal storedAvailable) {
        if (isBlockedStatus(activationStatus)) {
            return BigDecimal.ZERO;
        }
        return storedAvailable;
    }

    public static BigDecimal displayedAvailableBalance(final LineOfCredit lineOfCredit) {
        if (lineOfCredit == null || lineOfCredit.isBlocked()) {
            return BigDecimal.ZERO;
        }
        if (lineOfCredit.getSummary() == null) {
            return null;
        }
        return lineOfCredit.getSummary().getAvailableBalance();
    }

    public static void assertDrawdownAllowed(final LineOfCredit lineOfCredit) {
        if (lineOfCredit != null && lineOfCredit.isBlocked()) {
            throw new LineOfCreditBlockedException(lineOfCredit.getExternalId());
        }
    }

    /**
     * A blocked facility cannot take a higher approved limit. A reduction still uses the existing limit checks.
     */
    public static void assertLimitChangeAllowed(final LineOfCredit lineOfCredit) {
        if (lineOfCredit != null && lineOfCredit.isBlocked()) {
            throw validation("error.msg.loc.limit.change.blocked", "The approved limit cannot be increased while the facility is blocked.",
                    "state");
        }
    }

    public static boolean isBlockedStatus(final String activationStatus) {
        return activationStatus != null && "BLOCKED".equalsIgnoreCase(activationStatus.trim());
    }

    private static PlatformApiDataValidationException validation(final String code, final String message, final String parameter) {
        return new PlatformApiDataValidationException(List.of(ApiParameterError.parameterError(code, message, parameter)));
    }
}
