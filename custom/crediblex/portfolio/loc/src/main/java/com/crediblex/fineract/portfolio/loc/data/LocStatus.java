package com.crediblex.fineract.portfolio.loc.data;

import lombok.Getter;
import org.apache.fineract.infrastructure.core.data.EnumOptionData;

/**
 * Facility activation status. {@code LineOfCredit} stores this with {@code @Enumerated(STRING)}, so the database holds
 * the enum name. {@code BLOCKED} is new. Unblock all facilities before rolling back to an image that does not contain
 * it, or entity loading and {@code LocStatus.valueOf} fail for those rows.
 */
public enum LocStatus {

    SUBMITTED(50, "status.submitted"), APPROVED(150, "status.approved"), ACTIVE(200, "status.active"), BLOCKED(250,
            "status.blocked"), INACTIVE(300, "status.inactive"), SUSPENDED(400, "status.suspended"), CLOSED(500, "status.closed");

    @Getter
    final Integer value;
    @Getter
    final String code;

    LocStatus(Integer value, String code) {
        this.value = value;
        this.code = code;
    }

    public EnumOptionData getEnumOptionData() {
        return switch (this) {
            case SUBMITTED -> new EnumOptionData(this.value.longValue(), this.code, "Submitted");
            case APPROVED -> new EnumOptionData(this.value.longValue(), this.code, "Approved");
            case ACTIVE -> new EnumOptionData(this.value.longValue(), this.code, "Active");
            case BLOCKED -> new EnumOptionData(this.value.longValue(), this.code, "Blocked");
            case INACTIVE -> new EnumOptionData(this.value.longValue(), this.code, "Inactive");
            case SUSPENDED -> new EnumOptionData(this.value.longValue(), this.code, "Suspended");
            case CLOSED -> new EnumOptionData(this.value.longValue(), this.code, "Closed");
            default -> new EnumOptionData(0L, "error.msg.invalid.loc.activation.status", "Invalid Loc Activation Status");
        };
    }
}
