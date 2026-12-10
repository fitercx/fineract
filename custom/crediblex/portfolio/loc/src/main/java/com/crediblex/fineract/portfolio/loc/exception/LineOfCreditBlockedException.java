package com.crediblex.fineract.portfolio.loc.exception;

import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;

public class LineOfCreditBlockedException extends AbstractPlatformDomainRuleException {

    public static final String ERROR_CODE = "error.msg.line.of.credit.blocked";
    public static final String MESSAGE = "This facility is blocked. New drawdowns cannot be submitted or disbursed.";

    public LineOfCreditBlockedException(final String externalId) {
        super(ERROR_CODE, MESSAGE + (externalId == null || externalId.isBlank() ? "" : " Facility " + externalId + "."), externalId);
    }
}
