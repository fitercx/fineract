package com.crediblex.fineract.portfolio.loc.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditBlockedException;
import com.crediblex.fineract.portfolio.loc.service.LineOfCreditFacilityStatusChangeService;
import com.crediblex.fineract.portfolio.loc.service.LineOfCreditFacilityStatusPendingLock;
import com.crediblex.fineract.portfolio.loc.service.LineOfCreditFacilityStatusRules;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.apache.fineract.commands.domain.CommandSource;
import org.apache.fineract.commands.domain.CommandSourceRepository;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.service.NotificationWritePlatformService;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class LineOfCreditFacilityStatusRulesTest {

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

    private LineOfCreditFacilityStatusChangeService service;
    private LineOfCredit facility;

    @BeforeEach
    void setUp() {
        service = new LineOfCreditFacilityStatusChangeService(repository, noteRepository, commandSourceRepository, jdbcTemplate,
                new FromJsonHelper(), context, commandWriteService, notificationWritePlatformService, pendingLock);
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
    void blockedFacilityRejectsDrawdownsAndKeepsApprovedLimit() {
        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.BLOCKED);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.BLOCKED);
        assertThat(facility.getMaximumAmount()).isEqualByComparingTo(APPROVED_LIMIT);
        assertThat(facility.getApprovedCreditFacilityAmount()).isEqualByComparingTo(APPROVED_FACILITY);
        assertThat(facility.getSummary().getConsumedAmount()).isEqualByComparingTo(UTILIZATION);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance("BLOCKED", HEADROOM)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(facility.canDrawDown(LocalDate.of(2026, 6, 1))).isFalse();
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertDrawdownAllowed(facility))
                .isInstanceOf(LineOfCreditBlockedException.class);
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertLimitChangeAllowed(facility))
                .isInstanceOf(PlatformApiDataValidationException.class);
    }

    @Test
    void repaymentWhileBlockedKeepsDisplayedAvailableAtZeroAndUnblockRestoresHeadroom() {
        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.BLOCKED);
        facility.getSummary().setConsumedAmount(new BigDecimal("1500"));
        facility.getSummary().setAvailableBalance(new BigDecimal("8500"));

        assertThat(facility.getApprovedCreditFacilityAmount()).isEqualByComparingTo(APPROVED_FACILITY);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(facility.getSummary().getConsumedAmount()).isEqualByComparingTo("1500");

        LineOfCreditFacilityStatusRules.apply(facility, LocStatus.ACTIVE);

        assertThat(facility.getStatus()).isEqualTo(LocStatus.ACTIVE);
        assertThat(LineOfCreditFacilityStatusRules.displayedAvailableBalance(facility)).isEqualByComparingTo("8500");
        assertThat(facility.canDrawDown(LocalDate.of(2026, 6, 1))).isTrue();
    }

    @Test
    void approvedBlockWritesTheAuditFields() {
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
        verify(pendingLock).release(anyLong());
    }

    @Test
    void reasonIsRequired() {
        assertThatThrownBy(() -> LineOfCreditFacilityStatusRules.assertReason("  ")).isInstanceOf(PlatformApiDataValidationException.class);
    }

    private static LineOfCredit activeFacility() {
        final Client client = mock(Client.class);
        lenient().when(client.getId()).thenReturn(9L);
        final LineOfCreditSummary summary = new LineOfCreditSummary();
        summary.setConsumedAmount(UTILIZATION);
        summary.setAvailableBalance(HEADROOM);
        summary.setBlockedAmount(BigDecimal.ZERO);
        final LineOfCredit lineOfCredit = new LineOfCredit();
        lineOfCredit.setId(5L);
        lineOfCredit.setClient(client);
        lineOfCredit.setExternalId("LOC-5");
        lineOfCredit.setStatus(LocStatus.ACTIVE);
        lineOfCredit.setMaximumAmount(APPROVED_LIMIT);
        lineOfCredit.setApprovedCreditFacilityAmount(APPROVED_FACILITY);
        lineOfCredit.setSummary(summary);
        lineOfCredit.setEndDate(LocalDate.of(2027, 1, 1));
        lineOfCredit.getLineOfCreditStateChange().setActivateOnDate(LocalDate.of(2026, 1, 1));
        return lineOfCredit;
    }
}
