package com.crediblex.fineract.portfolio.loc.service;

import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNote;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNoteRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNoteType;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditNotFoundException;
import com.crediblex.fineract.portfolio.loc.infrastructure.event.business.domain.LineOfCreditUpdatedBusinessEvent;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.commands.domain.CommandSource;
import org.apache.fineract.commands.domain.CommandSourceRepository;
import org.apache.fineract.commands.exception.CommandNotAwaitingApprovalException;
import org.apache.fineract.commands.exception.CommandNotFoundException;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.jobs.service.SchedulerJobRunnerReadService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.service.NotificationWritePlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LineOfCreditFacilityStatusChangeService {

    static final String ACTION = LineOfCreditFacilityStatusPendingLock.ACTION;
    static final String ENTITY = LineOfCreditFacilityStatusPendingLock.ENTITY;
    static final int AWAITING_APPROVAL = LineOfCreditFacilityStatusPendingLock.AWAITING_APPROVAL;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;

    private final LineOfCreditRepositoryWrapper lineOfCreditRepository;
    private final LineOfCreditNoteRepository lineOfCreditNoteRepository;
    private final CommandSourceRepository commandSourceRepository;
    private final JdbcTemplate jdbcTemplate;
    private final FromJsonHelper fromJsonHelper;
    private final PlatformSecurityContext context;
    @Qualifier("portfolioCommandSourceWritePlatformServiceImpl")
    private final PortfolioCommandSourceWritePlatformService commandsSourceWritePlatformService;
    private final NotificationWritePlatformService notificationWritePlatformService;
    private final LineOfCreditFacilityStatusPendingLock pendingLock;
    private final BusinessEventNotifierService businessEventNotifierService;
    private final SchedulerJobRunnerReadService schedulerJobRunnerReadService;

    /**
     * Builds the command the checker will approve. The facility status is left unchanged until that approval.
     */
    public String prepareCommandJson(final Long clientId, final Long lineOfCreditId, final String rawJson) {
        final LineOfCredit lineOfCredit = loadForClient(clientId, lineOfCreditId);
        assertNoOtherPending(lineOfCreditId, null);
        final JsonObject request = parseObject(rawJson);
        final LocStatus target = parseTarget(text(request, "targetStatus", null));
        final String reason = StringUtils.trimToNull(text(request, "reason", null));
        LineOfCreditFacilityStatusRules.assertReason(reason);
        LineOfCreditFacilityStatusRules.assertTransition(lineOfCredit.getStatus(), target);

        final JsonObject enriched = new JsonObject();
        enriched.addProperty("targetStatus", target.name());
        enriched.addProperty("oldStatus", lineOfCredit.getStatus().name());
        enriched.addProperty("reason", reason);
        enriched.addProperty("approvedLimit", plain(lineOfCredit.getMaximumAmount()));
        enriched.addProperty("approvedCreditFacilityAmount", plain(lineOfCredit.getApprovedCreditFacilityAmount()));
        enriched.addProperty("consumedAmount", plain(summaryAmount(lineOfCredit, true)));
        enriched.addProperty("availableBalance", plain(summaryAmount(lineOfCredit, false)));
        return enriched.toString();
    }

    @Transactional
    public CommandProcessingResult apply(final JsonCommand command) {
        final Long lineOfCreditId = command.entityId();
        final LineOfCredit lineOfCredit = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        if (command.getClientId() != null) {
            assertClient(lineOfCredit, command.getClientId());
        }
        assertNoOtherPending(lineOfCreditId, command.getCommandId());

        final LocStatus target = parseTarget(command.stringValueOfParameterNamedAllowingNull("targetStatus"));
        final LocStatus oldStatus = parseTarget(command.stringValueOfParameterNamedAllowingNull("oldStatus"));
        final String reason = StringUtils.trimToNull(command.stringValueOfParameterNamedAllowingNull("reason"));
        LineOfCreditFacilityStatusRules.assertReason(reason);
        if (lineOfCredit.getStatus() != oldStatus) {
            throw validation("validation.msg.loc.status.stale",
                    "The facility status changed since this request was submitted. Withdraw it and submit a new one.", "targetStatus");
        }
        final BigDecimal approvedLimit = lineOfCredit.getMaximumAmount();
        final BigDecimal approvedFacilityAmount = lineOfCredit.getApprovedCreditFacilityAmount();
        final BigDecimal consumed = summaryAmount(lineOfCredit, true);
        LineOfCreditFacilityStatusRules.apply(lineOfCredit, target);
        this.lineOfCreditRepository.saveAndFlush(lineOfCredit);
        this.businessEventNotifierService.notifyPostBusinessEvent(new LineOfCreditUpdatedBusinessEvent(lineOfCredit));

        final String note = "Status " + oldStatus.name() + " → " + target.name() + ". Reason: " + reason + ". Approved limit: "
                + plain(approvedLimit) + ". Approved facility amount: " + plain(approvedFacilityAmount) + ". Utilization: "
                + plain(consumed) + ".";
        this.lineOfCreditNoteRepository.save(new LineOfCreditNote(lineOfCredit, note, LineOfCreditNoteType.FACILITY_STATUS_CHANGE));

        final Long makerId = makerId(command);
        final Long checkerId = this.context.authenticatedUser().getId();
        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("oldStatus", oldStatus.name());
        changes.put("newStatus", target.name());
        changes.put("reason", reason);
        changes.put("makerUserId", makerId);
        changes.put("checkerUserId", checkerId);
        changes.put("approvedLimit", plain(approvedLimit));
        changes.put("approvedCreditFacilityAmount", plain(approvedFacilityAmount));
        changes.put("consumedAmount", plain(consumed));
        changes.put("availableBalance", plain(LineOfCreditFacilityStatusRules.displayedAvailableBalance(lineOfCredit)));
        changes.put("outcome", "APPROVED");

        notifyUser(makerId, lineOfCredit.getId(),
                "Facility status change approved: " + oldStatus.name() + " → " + target.name() + ". " + reason);
        // The maker's own request has no command id yet. Releasing here would delete the guard before attach().
        if (command.getCommandId() != null) {
            this.pendingLock.release(lineOfCredit.getId());
        }

        return new CommandProcessingResultBuilder().withCommandId(command.getCommandId()).withEntityId(lineOfCredit.getId())
                .withClientId(lineOfCredit.getClient() == null ? null : lineOfCredit.getClient().getId()).with(changes).build();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pending(final Long clientId, final Long lineOfCreditId) {
        loadForClient(clientId, lineOfCreditId);
        final List<Map<String, Object>> rows = this.jdbcTemplate.query("""
                SELECT c.id, c.command_as_json, c.made_on_date_utc, u.id AS maker_id, u.username, u.firstname, u.lastname
                FROM m_portfolio_command_source c
                JOIN m_appuser u ON u.id = c.maker_id
                WHERE c.action_name = ? AND c.entity_name = ? AND c.resource_id = ? AND c.status = ?
                ORDER BY c.id DESC
                """, (rs, rowNum) -> {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("commandId", rs.getLong("id"));
            row.put("commandAsJson", rs.getString("command_as_json"));
            row.put("madeOn", rs.getObject("made_on_date_utc", OffsetDateTime.class));
            row.put("makerUserId", rs.getLong("maker_id"));
            final String name = StringUtils.trimToNull(
                    (StringUtils.defaultString(rs.getString("firstname")) + " " + StringUtils.defaultString(rs.getString("lastname")))
                            .trim());
            row.put("maker", name == null ? rs.getString("username") : name);
            return row;
        }, ACTION, ENTITY, lineOfCreditId, AWAITING_APPROVAL);
        if (rows.isEmpty()) {
            return Map.of();
        }
        final Map<String, Object> row = rows.get(0);
        final JsonObject payload = JsonParser.parseString(String.valueOf(row.get("commandAsJson"))).getAsJsonObject();
        final Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("commandId", row.get("commandId"));
        pending.put("oldStatus", text(payload, "oldStatus", null));
        pending.put("targetStatus", text(payload, "targetStatus", null));
        pending.put("reason", text(payload, "reason", null));
        pending.put("approvedLimit", text(payload, "approvedLimit", null));
        pending.put("approvedCreditFacilityAmount", text(payload, "approvedCreditFacilityAmount", null));
        pending.put("consumedAmount", text(payload, "consumedAmount", null));
        pending.put("maker", row.get("maker"));
        pending.put("makerUserId", row.get("makerUserId"));
        final OffsetDateTime madeOn = (OffsetDateTime) row.get("madeOn");
        pending.put("requestedOn",
                madeOn == null ? null : madeOn.atZoneSameInstant(DateUtils.getDateTimeZoneOfTenant()).toLocalDate().format(ISO));
        return pending;
    }

    @Transactional
    public CommandProcessingResult reject(final Long clientId, final Long lineOfCreditId, final Long commandId,
            final String rejectionComment) {
        final String comment = StringUtils.trimToNull(rejectionComment);
        LineOfCreditFacilityStatusRules.assertReason(comment);
        final LineOfCredit lineOfCredit = loadForClient(clientId, lineOfCreditId);
        final CommandSource commandSource = awaitingCommand(lineOfCreditId, commandId);
        final JsonObject payload = JsonParser.parseString(StringUtils.defaultIfBlank(commandSource.getCommandAsJson(), "{}"))
                .getAsJsonObject();
        payload.addProperty("rejectionComment", comment);
        payload.addProperty("outcome", "REJECTED");
        commandSource.setCommandAsJson(payload.toString());
        this.commandSourceRepository.saveAndFlush(commandSource);

        final Long resultId = this.commandsSourceWritePlatformService.rejectEntry(commandId);
        this.lineOfCreditNoteRepository
                .save(new LineOfCreditNote(lineOfCredit, "Rejected: " + comment, LineOfCreditNoteType.FACILITY_STATUS_REJECTED));
        final Long makerId = commandSource.getMaker() == null ? null : commandSource.getMaker().getId();
        notifyUser(makerId, lineOfCreditId, "Facility status change rejected. " + comment);
        this.pendingLock.release(lineOfCreditId);
        return new CommandProcessingResultBuilder().withCommandId(resultId).withEntityId(lineOfCreditId).withClientId(clientId).build();
    }

    @Transactional
    public CommandProcessingResult withdraw(final Long clientId, final Long lineOfCreditId, final Long commandId) {
        loadForClient(clientId, lineOfCreditId);
        final CommandSource commandSource = awaitingCommand(lineOfCreditId, commandId);
        final AppUser currentUser = this.context.authenticatedUser();
        if (commandSource.getMaker() == null || !currentUser.getId().equals(commandSource.getMaker().getId())) {
            throw validation("validation.msg.loc.status.withdraw.maker", "Only the maker can withdraw this status change.", "commandId");
        }
        this.schedulerJobRunnerReadService.isUpdatesAllowed();
        this.commandSourceRepository.delete(commandSource);
        this.pendingLock.release(lineOfCreditId);
        return new CommandProcessingResultBuilder().withCommandId(commandId).withEntityId(lineOfCreditId).withClientId(clientId).build();
    }

    private CommandSource awaitingCommand(final Long lineOfCreditId, final Long commandId) {
        final CommandSource commandSource = this.commandSourceRepository.findById(commandId)
                .orElseThrow(() -> new CommandNotFoundException(commandId));
        if (!commandSource.isMarkedAsAwaitingApproval() || !ACTION.equals(commandSource.getActionName())
                || !ENTITY.equals(commandSource.getEntityName()) || !lineOfCreditId.equals(commandSource.getResourceId())) {
            throw new CommandNotAwaitingApprovalException(commandId);
        }
        return commandSource;
    }

    private void assertNoOtherPending(final Long lineOfCreditId, final Long currentCommandId) {
        final Integer count;
        if (currentCommandId == null) {
            count = this.jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM m_portfolio_command_source
                    WHERE action_name = ? AND entity_name = ? AND resource_id = ? AND status = ?
                    """, Integer.class, ACTION, ENTITY, lineOfCreditId, AWAITING_APPROVAL);
        } else {
            count = this.jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM m_portfolio_command_source
                    WHERE action_name = ? AND entity_name = ? AND resource_id = ? AND status = ? AND id <> ?
                    """, Integer.class, ACTION, ENTITY, lineOfCreditId, AWAITING_APPROVAL, currentCommandId);
        }
        if (count != null && count > 0) {
            throw validation("validation.msg.loc.status.pending", LineOfCreditFacilityStatusRules.PENDING_MESSAGE, "targetStatus");
        }
    }

    private LineOfCredit loadForClient(final Long clientId, final Long lineOfCreditId) {
        final LineOfCredit lineOfCredit = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        assertClient(lineOfCredit, clientId);
        return lineOfCredit;
    }

    private void assertClient(final LineOfCredit lineOfCredit, final Long clientId) {
        if (lineOfCredit.getClient() == null || !clientId.equals(lineOfCredit.getClient().getId())) {
            throw new LineOfCreditNotFoundException(lineOfCredit.getId());
        }
    }

    private Long makerId(final JsonCommand command) {
        if (command.getCommandId() != null) {
            final CommandSource commandSource = this.commandSourceRepository.findById(command.getCommandId()).orElse(null);
            if (commandSource != null && commandSource.getMaker() != null) {
                return commandSource.getMaker().getId();
            }
        }
        return this.context.authenticatedUser().getId();
    }

    private void notifyUser(final Long userId, final Long lineOfCreditId, final String content) {
        if (userId == null) {
            return;
        }
        final Long actorId = this.context.authenticatedUser().getId();
        this.notificationWritePlatformService.notify(List.of(userId), "lineOfCredit", lineOfCreditId, ACTION, actorId, content, false);
    }

    private JsonObject parseObject(final String rawJson) {
        final JsonElement parsed = this.fromJsonHelper.parse(StringUtils.defaultIfBlank(rawJson, "{}"));
        if (parsed == null || !parsed.isJsonObject()) {
            throw validation("validation.msg.loc.status.invalid", "Facility status change request is invalid.", "targetStatus");
        }
        return parsed.getAsJsonObject();
    }

    private static LocStatus parseTarget(final String raw) {
        final String value = StringUtils.trimToNull(raw);
        if (value == null) {
            throw validation("validation.msg.loc.status.target.required", "Target status is required.", "targetStatus");
        }
        for (final LocStatus status : LocStatus.values()) {
            if (status.name().equals(value) && (status == LocStatus.BLOCKED || status == LocStatus.ACTIVE)) {
                return status;
            }
        }
        throw validation("validation.msg.loc.status.target.invalid", "Target status must be Blocked or Active.", "targetStatus");
    }

    private static BigDecimal summaryAmount(final LineOfCredit lineOfCredit, final boolean consumed) {
        if (lineOfCredit.getSummary() == null) {
            return BigDecimal.ZERO;
        }
        final BigDecimal amount = consumed ? lineOfCredit.getSummary().getConsumedAmount()
                : lineOfCredit.getSummary().getAvailableBalance();
        return amount == null ? BigDecimal.ZERO : amount;
    }

    private static String plain(final BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toPlainString();
    }

    private static String text(final JsonObject object, final String name, final String fallback) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
            return fallback;
        }
        return object.get(name).getAsString();
    }

    private static PlatformApiDataValidationException validation(final String code, final String message, final String parameter) {
        return new PlatformApiDataValidationException(List.of(ApiParameterError.parameterError(code, message, parameter)));
    }
}
