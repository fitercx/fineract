package com.crediblex.fineract.portfolio.loc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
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
import java.util.Optional;
import org.apache.fineract.commands.domain.CommandSource;
import org.apache.fineract.commands.domain.CommandSourceRepository;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.event.business.domain.BusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.service.NotificationWritePlatformService;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class LineOfCreditExpiryChangeServiceTest {

    private static final Long CLIENT_ID = 10414L;
    private static final Long LOC_ID = 4243L;
    private static final Long COMMAND_ID = 15L;
    private static final Long MAKER_ID = 9L;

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

    private final FromJsonHelper fromJsonHelper = new FromJsonHelper();
    private LineOfCreditExpiryChangeService service;

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "default", "UTC", null));
        service = new LineOfCreditExpiryChangeService(lineOfCreditRepository, lineOfCreditNoteRepository, commandSourceRepository,
                jdbcTemplate, fromJsonHelper, context, commandsSourceWritePlatformService, notificationWritePlatformService,
                expiryPendingLock, businessEventNotifierService);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void approvalPublishesTheUpdatedFacilityAndLeavesStatusUnchanged() {
        final LineOfCredit lineOfCredit = inactiveFacility(LocalDate.of(2027, 6, 1));
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any(), any())).thenReturn(0);
        final AppUser maker = mock(AppUser.class);
        when(maker.getId()).thenReturn(MAKER_ID);
        final CommandSource commandSource = mock(CommandSource.class);
        when(commandSource.getMaker()).thenReturn(maker);
        when(commandSourceRepository.findById(COMMAND_ID)).thenReturn(Optional.of(commandSource));
        when(context.authenticatedUser()).thenReturn(maker);

        final CommandProcessingResult result = service.apply(
                command("""
                        {"dateFormat":"yyyy-MM-dd","locale":"en","endDate":"2028-06-01","oldEndDate":"2027-06-01","comment":"extend inactive facility"}
                        """));

        assertThat(lineOfCredit.getStatus()).isEqualTo(LocStatus.INACTIVE);
        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2028, 6, 1));
        assertThat(result.getChanges()).containsEntry("message", LineOfCreditExpiryDateRules.INACTIVE_MESSAGE);

        final ArgumentCaptor<BusinessEvent<?>> event = ArgumentCaptor.forClass(BusinessEvent.class);
        final InOrder order = inOrder(lineOfCreditRepository, lineOfCreditNoteRepository, businessEventNotifierService);
        order.verify(lineOfCreditRepository).saveAndFlush(lineOfCredit);
        order.verify(lineOfCreditNoteRepository).save(any());
        order.verify(businessEventNotifierService).notifyPostBusinessEvent(event.capture());
        assertThat(event.getValue()).isInstanceOf(LineOfCreditUpdatedBusinessEvent.class);
        final LineOfCredit published = (LineOfCredit) event.getValue().get();
        assertThat(published.getStatus()).isEqualTo(LocStatus.INACTIVE);
        assertThat(published.getEndDate()).isEqualTo(LocalDate.of(2028, 6, 1));
        verify(expiryPendingLock).release(LOC_ID);
    }

    @Test
    void preparingTheMakerRequestDoesNotPublishTheEvent() {
        final LineOfCredit lineOfCredit = inactiveFacility(LocalDate.of(2027, 6, 1));
        when(lineOfCreditRepository.findOneWithNotFoundDetection(LOC_ID)).thenReturn(lineOfCredit);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any(), any(), any())).thenReturn(0);

        final String prepared = service.prepareCommandJson(CLIENT_ID, LOC_ID, """
                {"dateFormat":"yyyy-MM-dd","locale":"en","endDate":"2028-06-01","comment":"extend inactive facility"}
                """);

        assertThat(prepared).contains("\"changeType\":\"Extension\"");
        assertThat(lineOfCredit.getEndDate()).isEqualTo(LocalDate.of(2027, 6, 1));
        verifyNoInteractions(businessEventNotifierService);
    }

    private LineOfCredit inactiveFacility(final LocalDate endDate) {
        final Client client = mock(Client.class);
        when(client.getId()).thenReturn(CLIENT_ID);
        final LineOfCredit lineOfCredit = new TestLineOfCredit();
        lineOfCredit.setId(LOC_ID);
        lineOfCredit.setClient(client);
        lineOfCredit.setStatus(LocStatus.INACTIVE);
        lineOfCredit.setStartDate(LocalDate.of(2026, 6, 1));
        lineOfCredit.setEndDate(endDate);
        return lineOfCredit;
    }

    private static final class TestLineOfCredit extends LineOfCredit {}

    private JsonCommand command(final String json) {
        final JsonElement parsed = fromJsonHelper.parse(json);
        return JsonCommand.fromExistingCommand(COMMAND_ID, json, parsed, fromJsonHelper, "LINE_OF_CREDIT", LOC_ID, null, null, CLIENT_ID,
                null, null, null, null, null, null, null, null, null);
    }
}
