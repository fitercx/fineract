package com.crediblex.fineract.portfolio.loc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loc.data.LocStatus;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditNoteRepository;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.infrastructure.event.business.domain.LineOfCreditUpdatedBusinessEvent;
import com.google.gson.JsonElement;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.fineract.commands.domain.CommandSource;
import org.apache.fineract.commands.domain.CommandSourceRepository;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.event.business.domain.BusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierServiceImpl;
import org.apache.fineract.infrastructure.event.business.service.ExternalBusinessEventConfigurationService;
import org.apache.fineract.infrastructure.event.business.service.TransactionHelper;
import org.apache.fineract.infrastructure.event.external.service.ExternalEventService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.service.NotificationWritePlatformService;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionExecution;

@ExtendWith(MockitoExtension.class)
class LineOfCreditExpiryChangeServiceTest {

    private static final Long CLIENT_ID = 10414L;
    private static final Long LOC_ID = 4243L;
    private static final Long COMMAND_ID = 15L;
    private static final Long MAKER_ID = 9L;
    private static final Long CHECKER_ID = 99L;
    private static final LocalDate REVIEW_DATE = LocalDate.of(2027, 3, 1);
    private static final LocalDate LATER_REVIEW_DATE = LocalDate.of(2027, 9, 1);

    @Mock
    private LineOfCreditRepositoryWrapper lineOfCreditRepository;
    @Mock
    private LineOfCreditNoteRepository lineOfCreditNoteRepository;
    @Mock
    private CommandSourceRepository commandSourceRepository;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private PlatformSecurityContext context;
    @Mock
    private PortfolioCommandSourceWritePlatformService commandsSourceWritePlatformService;
    @Mock
    private NotificationWritePlatformService notificationWritePlatformService;
    @Mock
    private LineOfCreditExpiryPendingLock expiryPendingLock;
    @Mock
    private BusinessEventNotifierService businessEventNotifierService;
    @Mock
    private ExternalEventService externalEventService;
    @Mock
    private ExternalBusinessEventConfigurationService externalBusinessEventConfigurationService;
    @Mock
    private FineractProperties fineractProperties;

    private final FromJsonHelper fromJsonHelper = new FromJsonHelper();
    private LineOfCreditExpiryChangeService service;
    private BusinessEventNotifierServiceImpl notifier;

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "default", "UTC", null));
        service = newService(businessEventNotifierService);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("approvals")
    void approvalPublishesTheUpdatedFacilityAndLeavesStatusUnchanged(final ApprovalCase approval) {
        final LineOfCredit lineOfCredit = stubApprovableFacility(approval.status(), approval.currentEnd(), approval.currentReview());

        final CommandProcessingResult result = service
                .apply(approvalCommand(approval.currentEnd(), approval.newEnd(), approval.currentReview(), approval.newReview()));

        assertThat(lineOfCredit.getStatus()).isEqualTo(approval.status());
        assertThat(lineOfCredit.getEndDate()).isEqualTo(approval.newEnd());
        assertThat(lineOfCredit.getInterimReviewDate()).isEqualTo(approval.newReview());
        assertThat(result.getChanges()).containsEntry("changeType", approval.changeType());
        if (approval.status() == LocStatus.INACTIVE) {
            assertThat(result.getChanges()).containsEntry("message", LineOfCreditExpiryDateRules.INACTIVE_MESSAGE);
        } else {
            assertThat(result.getChanges()).doesNotContainKey("message");
        }

        final ArgumentCaptor<BusinessEvent<?>> event = ArgumentCaptor.forClass(BusinessEvent.class);
        final InOrder order = inOrder(lineOfCreditRepository, lineOfCreditNoteRepository, businessEventNotifierService);
        order.verify(lineOfCreditRepository).saveAndFlush(lineOfCredit);
        order.verify(lineOfCreditNoteRepository).save(any());
        order.verify(businessEventNotifierService).notifyPostBusinessEvent(event.capture());
        assertThat(event.getValue()).isInstanceOf(LineOfCreditUpdatedBusinessEvent.class);
        final LineOfCredit published = (LineOfCredit) event.getValue().get();
        assertThat(published.getStatus()).isEqualTo(approval.status());
        assertThat(published.getEndDate()).isEqualTo(approval.newEnd());
        assertThat(published.getInterimReviewDate()).isEqualTo(approval.newReview());
        verify(expiryPendingLock).release(LOC_ID);
    }

    @Test
    void preparingTheMakerRequestDoesNotPublishTheEvent() {
        final LineOfCredit lineOfCredit = facility(LocStatus.INACTIVE, LocalDate.of(2027, 6, 1), null);
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any())).thenReturn(0);

        final String prepared = service.prepareCommandJson(CLIENT_ID, LOC_ID, """
                {"dateFormat":"yyyy-MM-dd","locale":"en","endDate":"2028-06-01","comment":"extend inactive facility"}
                """);

        assertThat(prepared).contains("\"changeType\":\"Extension\"");
        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2027, 6, 1));
        verifyNoInteractions(businessEventNotifierService);
    }

    @Test
    void committedApprovalPostsTheEventOnce() {
        final LineOfCredit lineOfCredit = stubApprovableFacility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();
        final TransactionExecution tx = mock(TransactionExecution.class);
        notifier.afterBegin(tx, null);
        try {
            real.apply(approvalCommand(LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, LATER_REVIEW_DATE));
            verifyNoInteractions(externalEventService);
            notifier.beforeCommit(tx);

            final ArgumentCaptor<LineOfCreditUpdatedBusinessEvent> posted = ArgumentCaptor.forClass(LineOfCreditUpdatedBusinessEvent.class);
            verify(externalEventService, times(1)).postEvent(posted.capture());
            assertThat(posted.getValue().get().getStatus()).isEqualTo(LocStatus.ACTIVE);
            assertThat(posted.getValue().get().getEndDate()).isEqualTo(LocalDate.of(2028, 6, 1));
            assertThat(posted.getValue().get().getInterimReviewDate()).isEqualTo(LATER_REVIEW_DATE);
            assertThat(lineOfCredit.getStatus()).isEqualTo(LocStatus.ACTIVE);
        } finally {
            notifier.afterCommit(tx, null);
        }
    }

    @Test
    void rolledBackApprovalDropsTheEvent() {
        stubApprovableFacility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();
        final TransactionExecution tx = mock(TransactionExecution.class);
        notifier.afterBegin(tx, null);
        try {
            real.apply(approvalCommand(LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, LATER_REVIEW_DATE));
            verifyNoInteractions(externalEventService);
        } finally {
            notifier.afterRollback(tx, null);
        }
        verifyNoInteractions(externalEventService);
    }

    @Test
    void rejectPublishesNothing() {
        final LineOfCredit lineOfCredit = facility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        final AppUser maker = user(MAKER_ID);
        awaitingCommand(maker);
        when(commandsSourceWritePlatformService.rejectEntry(COMMAND_ID)).thenReturn(COMMAND_ID);
        final AppUser checker = user(CHECKER_ID);
        when(context.authenticatedUser()).thenReturn(checker);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();

        finishWithoutPosting(() -> real.reject(CLIENT_ID, LOC_ID, COMMAND_ID, "dates are wrong"));

        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2027, 6, 1));
        assertThat(lineOfCredit.getInterimReviewDate()).isEqualTo(REVIEW_DATE);
    }

    @Test
    void withdrawPublishesNothing() {
        final LineOfCredit lineOfCredit = facility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        final AppUser maker = user(MAKER_ID);
        awaitingCommand(maker);
        when(context.authenticatedUser()).thenReturn(maker);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();

        finishWithoutPosting(() -> real.withdraw(CLIENT_ID, LOC_ID, COMMAND_ID));

        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2027, 6, 1));
        verify(commandSourceRepository).delete(any(CommandSource.class));
    }

    @Test
    void staleEndDatePublishesNothing() {
        final LineOfCredit lineOfCredit = stubLoadedFacility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();

        finishWithoutPosting(() -> assertThatThrownBy(() -> real.apply(command(staleCommand("2026-01-01", "2027-03-01", "stale end date"))))
                .isInstanceOf(PlatformApiDataValidationException.class));

        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2027, 6, 1));
    }

    @Test
    void staleReviewDatePublishesNothing() {
        final LineOfCredit lineOfCredit = stubLoadedFacility(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), REVIEW_DATE);
        final LineOfCreditExpiryChangeService real = serviceBackedByRealNotifier();

        finishWithoutPosting(
                () -> assertThatThrownBy(() -> real.apply(command(staleCommand("2027-06-01", "2026-01-01", "stale review date"))))
                        .isInstanceOf(PlatformApiDataValidationException.class));

        assertThat(lineOfCredit.getInterimReviewDate()).isEqualTo(REVIEW_DATE);
    }

    private static Stream<ApprovalCase> approvals() {
        return Stream.of(
                new ApprovalCase(LocStatus.INACTIVE, LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, REVIEW_DATE,
                        LineOfCreditExpiryDateRules.EXTENSION),
                new ApprovalCase(LocStatus.INACTIVE, LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, LATER_REVIEW_DATE,
                        LineOfCreditExpiryDateRules.EXTENSION),
                new ApprovalCase(LocStatus.INACTIVE, LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, null,
                        LineOfCreditExpiryDateRules.EXTENSION),
                new ApprovalCase(LocStatus.ACTIVE, LocalDate.of(2027, 6, 1), LocalDate.of(2028, 6, 1), REVIEW_DATE, LATER_REVIEW_DATE,
                        LineOfCreditExpiryDateRules.EXTENSION),
                new ApprovalCase(LocStatus.ACTIVE, LocalDate.of(2028, 6, 1), LocalDate.of(2027, 6, 1), REVIEW_DATE, REVIEW_DATE,
                        LineOfCreditExpiryDateRules.REDUCTION));
    }

    private LineOfCredit stubLoadedFacility(final LocStatus status, final LocalDate endDate, final LocalDate reviewDate) {
        final LineOfCredit lineOfCredit = facility(status, endDate, reviewDate);
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any(), any())).thenReturn(0);
        return lineOfCredit;
    }

    private LineOfCredit stubApprovableFacility(final LocStatus status, final LocalDate endDate, final LocalDate reviewDate) {
        final LineOfCredit lineOfCredit = stubLoadedFacility(status, endDate, reviewDate);
        final AppUser maker = user(MAKER_ID);
        final CommandSource commandSource = mock(CommandSource.class);
        when(commandSource.getMaker()).thenReturn(maker);
        when(commandSourceRepository.findById(COMMAND_ID)).thenReturn(Optional.of(commandSource));
        when(context.authenticatedUser()).thenReturn(maker);
        return lineOfCredit;
    }

    private void finishWithoutPosting(final Runnable action) {
        final TransactionExecution tx = mock(TransactionExecution.class);
        notifier.afterBegin(tx, null);
        try {
            action.run();
            notifier.beforeCommit(tx);
            verifyNoInteractions(externalEventService);
        } finally {
            notifier.afterCommit(tx, null);
        }
    }

    private LineOfCreditExpiryChangeService serviceBackedByRealNotifier() {
        final HashMap<BusinessDateType, LocalDate> dates = new HashMap<>();
        dates.put(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 12, 15));
        dates.put(BusinessDateType.COB_DATE, LocalDate.of(2026, 12, 14));
        ThreadLocalContextUtil.setBusinessDates(dates);

        final FineractProperties.FineractEventsProperties events = new FineractProperties.FineractEventsProperties();
        final FineractProperties.FineractExternalEventsProperties external = new FineractProperties.FineractExternalEventsProperties();
        external.setEnabled(true);
        events.setExternal(external);
        lenient().when(fineractProperties.getEvents()).thenReturn(events);
        lenient().when(externalBusinessEventConfigurationService.isExternalEventConfiguredForPosting(any())).thenReturn(true);
        final TransactionHelper transactionHelper = mock(TransactionHelper.class, invocation -> {
            if ("hasTransaction".equals(invocation.getMethod().getName())) {
                return true;
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        notifier = new BusinessEventNotifierServiceImpl(externalEventService, fineractProperties, transactionHelper,
                externalBusinessEventConfigurationService);
        return newService(notifier);
    }

    private LineOfCreditExpiryChangeService newService(final BusinessEventNotifierService businessEventNotifier) {
        return new LineOfCreditExpiryChangeService(lineOfCreditRepository, lineOfCreditNoteRepository, commandSourceRepository,
                jdbcTemplate, fromJsonHelper, context, commandsSourceWritePlatformService, notificationWritePlatformService,
                expiryPendingLock, businessEventNotifier);
    }

    private CommandSource awaitingCommand(final AppUser maker) {
        final CommandSource commandSource = mock(CommandSource.class);
        when(commandSource.isMarkedAsAwaitingApproval()).thenReturn(true);
        when(commandSource.getActionName()).thenReturn(LineOfCreditExpiryChangeService.ACTION);
        when(commandSource.getEntityName()).thenReturn(LineOfCreditExpiryChangeService.ENTITY);
        when(commandSource.getResourceId()).thenReturn(LOC_ID);
        when(commandSource.getMaker()).thenReturn(maker);
        when(commandSourceRepository.findById(COMMAND_ID)).thenReturn(Optional.of(commandSource));
        return commandSource;
    }

    private LineOfCredit facility(final LocStatus status, final LocalDate endDate, final LocalDate reviewDate) {
        final Client client = mock(Client.class);
        when(client.getId()).thenReturn(CLIENT_ID);
        final LineOfCredit lineOfCredit = new TestLineOfCredit();
        lineOfCredit.setId(LOC_ID);
        lineOfCredit.setClient(client);
        lineOfCredit.setStatus(status);
        lineOfCredit.setStartDate(LocalDate.of(2026, 6, 1));
        lineOfCredit.setEndDate(endDate);
        lineOfCredit.setInterimReviewDate(reviewDate);
        return lineOfCredit;
    }

    private static final class TestLineOfCredit extends LineOfCredit {}

    private JsonCommand approvalCommand(final LocalDate currentEnd, final LocalDate newEnd, final LocalDate currentReview,
            final LocalDate newReview) {
        final String json = "{\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\",\"endDate\":\"" + newEnd + "\",\"oldEndDate\":\"" + currentEnd
                + "\",\"interimReviewDate\":" + jsonDate(newReview) + ",\"oldInterimReviewDate\":" + jsonDate(currentReview)
                + ",\"comment\":\"approved expiry change\"}";
        return command(json);
    }

    private static String jsonDate(final LocalDate date) {
        return date == null ? "null" : "\"" + date + "\"";
    }

    private static String staleCommand(final String oldEndDate, final String oldReviewDate, final String comment) {
        return "{\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\",\"endDate\":\"2028-06-01\",\"oldEndDate\":\"" + oldEndDate
                + "\",\"interimReviewDate\":\"2027-03-01\",\"oldInterimReviewDate\":\"" + oldReviewDate + "\",\"comment\":\"" + comment
                + "\"}";
    }

    private JsonCommand command(final String json) {
        final JsonElement parsed = fromJsonHelper.parse(json);
        return JsonCommand.fromExistingCommand(COMMAND_ID, json, parsed, fromJsonHelper, "LINE_OF_CREDIT", LOC_ID, null, null, CLIENT_ID,
                null, null, null, null, null, null, null, null, null);
    }

    private static AppUser user(final Long id) {
        final AppUser user = mock(AppUser.class);
        when(user.getId()).thenReturn(id);
        return user;
    }

    private record ApprovalCase(LocStatus status, LocalDate currentEnd, LocalDate newEnd, LocalDate currentReview, LocalDate newReview,
            String changeType) {

        @Override
        public String toString() {
            return status + " " + changeType + " review " + currentReview + " -> " + newReview;
        }
    }
}
