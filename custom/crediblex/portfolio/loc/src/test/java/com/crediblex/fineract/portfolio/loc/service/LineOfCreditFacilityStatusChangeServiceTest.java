package com.crediblex.fineract.portfolio.loc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNote;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNoteRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.infrastructure.event.business.domain.LineOfCreditUpdatedBusinessEvent;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.apache.fineract.commands.domain.CommandSource;
import org.apache.fineract.commands.domain.CommandSourceRepository;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.jobs.service.SchedulerJobRunnerReadService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.service.NotificationWritePlatformService;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class LineOfCreditFacilityStatusChangeServiceTest {

    private static final BigDecimal APPROVED_LIMIT = new BigDecimal("10000");
    private static final BigDecimal APPROVED_FACILITY = new BigDecimal("10000");
    private static final BigDecimal UTILIZATION = new BigDecimal("2500");
    private static final BigDecimal HEADROOM = new BigDecimal("7500");

    @Mock
    private LineOfCreditRepositoryWrapper repository;
    @Mock
    private LineOfCreditNoteRepository noteRepository;
    @Mock
    private CommandSourceRepository commandSourceRepository;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private PlatformSecurityContext context;
    @Mock
    private PortfolioCommandSourceWritePlatformService commandWriteService;
    @Mock
    private NotificationWritePlatformService notificationWritePlatformService;
    @Mock
    private LineOfCreditFacilityStatusPendingLock pendingLock;
    @Mock
    private BusinessEventNotifierService businessEventNotifierService;
    @Mock
    private SchedulerJobRunnerReadService schedulerJobRunnerReadService;

    private LineOfCreditFacilityStatusChangeService service;
    private LineOfCredit facility;

    @BeforeEach
    void setUp() {
        service = new LineOfCreditFacilityStatusChangeService(repository, noteRepository, commandSourceRepository, jdbcTemplate,
                new FromJsonHelper(), context, commandWriteService, notificationWritePlatformService, pendingLock,
                businessEventNotifierService, schedulerJobRunnerReadService);
        facility = activeFacility();
    }

    @Test
    void makerRequestLeavesTheFacilityActive() {
        when(repository.findOneWithNotFoundDetection(5L)).thenReturn(facility);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any())).thenReturn(0);

        final String commandJson = service.prepareCommandJson(9L, 5L, "{\"targetStatus\":\"BLOCKED\",\"reason\":\"Stop drawdowns\"}");

        assertThat(facility.getStatus()).isEqualTo(LocStatus.ACTIVE);
        assertThat(facility.getSummary().getAvailableBalance()).isEqualByComparingTo(HEADROOM);
        assertThat(commandJson).contains("\"targetStatus\":\"BLOCKED\"").contains("\"oldStatus\":\"ACTIVE\"")
                .contains("Stop drawdowns");
    }

    @Test
    void approvedBlockWritesTheAuditFieldsAndReleasesTheSlot() {
        final AppUser maker = mock(AppUser.class);
        final AppUser checker = mock(AppUser.class);
        final CommandSource commandSource = mock(CommandSource.class);
        when(maker.getId()).thenReturn(7L);
        when(checker.getId()).thenReturn(8L);
        when(commandSource.getMaker()).thenReturn(maker);
        when(context.authenticatedUser()).thenReturn(checker);
        when(commandSourceRepository.findById(77L)).thenReturn(Optional.of(commandSource));
        when(repository.findOneWithNotFoundDetection(5L)).thenReturn(facility);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any(), any())).thenReturn(0);

        final String json = """
                {"targetStatus":"BLOCKED","oldStatus":"ACTIVE","reason":"Credit hold","approvedLimit":"10000","approvedCreditFacilityAmount":"10000","consumedAmount":"2500","availableBalance":"7500"}
                """;
        final FromJsonHelper helper = new FromJsonHelper();
        final JsonCommand checkerCommand = JsonCommand.fromExistingCommand(77L, json, JsonParser.parseString(json), helper,
                "LINE_OF_CREDIT", 5L, null, null, null, null, null, null, null);

        final CommandProcessingResult result = service.apply(checkerCommand);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.BLOCKED);
        assertThat(facility.getMaximumAmount()).isEqualByComparingTo(APPROVED_LIMIT);
        assertThat(result.getChanges()).containsEntry("oldStatus", "ACTIVE").containsEntry("newStatus", "BLOCKED")
                .containsEntry("reason", "Credit hold").containsEntry("makerUserId", 7L).containsEntry("checkerUserId", 8L)
                .containsEntry("approvedCreditFacilityAmount", "10000").containsEntry("availableBalance", "0");
        final ArgumentCaptor<LineOfCreditNote> note = ArgumentCaptor.forClass(LineOfCreditNote.class);
        verify(noteRepository).save(note.capture());
        assertThat(note.getValue().getNote()).contains("ACTIVE").contains("BLOCKED").contains("Credit hold").contains("10000");
        verify(pendingLock).release(5L);
        final ArgumentCaptor<LineOfCreditUpdatedBusinessEvent> event = ArgumentCaptor.forClass(LineOfCreditUpdatedBusinessEvent.class);
        verify(businessEventNotifierService).notifyPostBusinessEvent(event.capture());
        assertThat(event.getValue().get().getStatus()).isEqualTo(LocStatus.BLOCKED);
        assertThat(event.getValue().get().getMaximumAmount()).isEqualByComparingTo(APPROVED_LIMIT);
    }

    @Test
    void makerApplyLeavesThePendingSlotHeld() {
        final AppUser maker = mock(AppUser.class);
        when(maker.getId()).thenReturn(7L);
        when(context.authenticatedUser()).thenReturn(maker);
        when(repository.findOneWithNotFoundDetection(5L)).thenReturn(facility);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any())).thenReturn(0);

        final String json = """
                {"targetStatus":"BLOCKED","oldStatus":"ACTIVE","reason":"Credit hold","approvedLimit":"10000","approvedCreditFacilityAmount":"10000","consumedAmount":"2500","availableBalance":"7500"}
                """;
        final FromJsonHelper helper = new FromJsonHelper();
        final JsonCommand makerCommand = JsonCommand.fromExistingCommand(null, json, JsonParser.parseString(json), helper, "LINE_OF_CREDIT",
                5L, null, null, null, null, null, null, null);

        service.apply(makerCommand);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.BLOCKED);
        verify(pendingLock, never()).release(anyLong());
    }

    @Test
    void withdrawChecksUpdatesAreAllowedBeforeDeleting() {
        final AppUser maker = mock(AppUser.class);
        final CommandSource commandSource = mock(CommandSource.class);
        when(maker.getId()).thenReturn(7L);
        when(context.authenticatedUser()).thenReturn(maker);
        when(commandSource.getMaker()).thenReturn(maker);
        when(commandSource.isMarkedAsAwaitingApproval()).thenReturn(true);
        when(commandSource.getActionName()).thenReturn("CHANGEFACILITYSTATUS");
        when(commandSource.getEntityName()).thenReturn("LINE_OF_CREDIT");
        when(commandSource.getResourceId()).thenReturn(5L);
        when(commandSourceRepository.findById(77L)).thenReturn(Optional.of(commandSource));
        when(repository.findOneWithNotFoundDetection(5L)).thenReturn(facility);

        service.withdraw(9L, 5L, 77L);

        final InOrder order = inOrder(schedulerJobRunnerReadService, commandSourceRepository);
        order.verify(schedulerJobRunnerReadService).isUpdatesAllowed();
        order.verify(commandSourceRepository).delete(commandSource);
        verify(pendingLock).release(5L);
    }

    private static LineOfCredit activeFacility() {
        final Client client = mock(Client.class);
        lenient().when(client.getId()).thenReturn(9L);
        final LineOfCredit lineOfCredit = new LineOfCredit(client, LocProductType.RECEIVABLE, APPROVED_LIMIT, LocalDate.of(2026, 1, 1),
                LocalDate.of(2027, 1, 1), APPROVED_FACILITY, "LOC-5", "AED", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
        lineOfCredit.setId(5L);
        lineOfCredit.setStatus(LocStatus.ACTIVE);
        lineOfCredit.getSummary().setConsumedAmount(UTILIZATION);
        lineOfCredit.getSummary().setAvailableBalance(HEADROOM);
        lineOfCredit.getSummary().setBlockedAmount(BigDecimal.ZERO);
        lineOfCredit.getLineOfCreditStateChange().setActivateOnDate(LocalDate.of(2026, 1, 1));
        return lineOfCredit;
    }
}
