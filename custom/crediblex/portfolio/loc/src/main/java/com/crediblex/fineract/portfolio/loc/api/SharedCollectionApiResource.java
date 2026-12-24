package com.crediblex.fineract.portfolio.loc.api;

import com.crediblex.fineract.portfolio.loc.collection.SharedCollectionAccountReadService;
import com.crediblex.fineract.portfolio.loc.collection.SharedCollectionAccountReadService.CollectionSummary;
import com.crediblex.fineract.portfolio.loc.commands.LineOfCreditCommandWrapperBuilder;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.loc.exception.LineOfCreditNotFoundException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.serialization.DefaultToApiJsonSerializer;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Path("/v1/clients")
@Component
@Consumes({ MediaType.APPLICATION_JSON })
@Produces({ MediaType.APPLICATION_JSON })
@RequiredArgsConstructor
@Tag(name = "Line of Credit", description = "Shared collection accounts")
public class SharedCollectionApiResource {

    private final PlatformSecurityContext context;
    private final SharedCollectionAccountReadService readService;
    private final LineOfCreditRepositoryWrapper lineOfCreditRepository;
    private final PortfolioCommandSourceWritePlatformService commandService;
    private final DefaultToApiJsonSerializer<CollectionSummary> serializer;

    @GET
    @Path("{clientId}/creditlines/{lineOfCreditId}/collectionaccounts")
    @Operation(summary = "List shared collection accounts", description = "Total, unallocated and per-drawdown reserved money.")
    public String retrieve(@PathParam("clientId") final Long clientId, @PathParam("lineOfCreditId") final Long lineOfCreditId) {
        this.context.authenticatedUser().validateHasReadPermission(LineOfCreditApiConstants.LINE_OF_CREDIT);
        return this.serializer.serialize(this.readService.retrieve(clientId, lineOfCreditId));
    }

    @GET
    @Path("collectionaccounts/{savingsAccountId}")
    @Operation(summary = "Look up a savings account", description = "shared is false for an ordinary savings account.")
    public String retrieveBySavingsAccount(@PathParam("savingsAccountId") final Long savingsAccountId) {
        this.context.authenticatedUser().validateHasReadPermission(LineOfCreditApiConstants.LINE_OF_CREDIT);
        return this.serializer.serialize(this.readService.retrieveBySavingsAccount(savingsAccountId));
    }

    @GET
    @Path("collectionreserves/{savingsAccountId}/{loanId}")
    @Operation(summary = "Reserve movements of one drawdown", description = "shared is false when the drawdown has its own account.")
    public String retrieveLoanReserve(@PathParam("savingsAccountId") final Long savingsAccountId, @PathParam("loanId") final Long loanId) {
        this.context.authenticatedUser().validateHasReadPermission(LineOfCreditApiConstants.LINE_OF_CREDIT);
        return this.serializer.serialize(this.readService.retrieveLoanReserve(savingsAccountId, loanId));
    }

    @POST
    @Path("{clientId}/creditlines/{lineOfCreditId}/setsharedcollection")
    @Operation(summary = "Turn shared collection on or off for new drawdowns")
    public String setSharedCollection(@PathParam("clientId") final Long clientId, @PathParam("lineOfCreditId") final Long lineOfCreditId,
            final String body) {
        return run(clientId, lineOfCreditId, body, new LineOfCreditCommandWrapperBuilder().setSharedCollection(lineOfCreditId, clientId));
    }

    @POST
    @Path("{clientId}/creditlines/{lineOfCreditId}/collectionaccounts")
    @Operation(summary = "Get or create the shared account", description = "approvedBuyerId is required for receivable lines of credit.")
    public String open(@PathParam("clientId") final Long clientId, @PathParam("lineOfCreditId") final Long lineOfCreditId,
            final String body) {
        return run(clientId, lineOfCreditId, body, new LineOfCreditCommandWrapperBuilder().openCollectionAccount(lineOfCreditId, clientId));
    }

    @POST
    @Path("{clientId}/creditlines/{lineOfCreditId}/allocatecollection")
    @Operation(summary = "Reserve unallocated money for drawdowns")
    public String allocate(@PathParam("clientId") final Long clientId, @PathParam("lineOfCreditId") final Long lineOfCreditId,
            final String body) {
        return run(clientId, lineOfCreditId, body, new LineOfCreditCommandWrapperBuilder().allocateCollection(lineOfCreditId, clientId));
    }

    @POST
    @Path("{clientId}/creditlines/{lineOfCreditId}/releasecollection")
    @Operation(summary = "Return a drawdown's reserved money to unallocated")
    public String release(@PathParam("clientId") final Long clientId, @PathParam("lineOfCreditId") final Long lineOfCreditId,
            final String body) {
        return run(clientId, lineOfCreditId, body, new LineOfCreditCommandWrapperBuilder().releaseCollection(lineOfCreditId, clientId));
    }

    private String run(final Long clientId, final Long lineOfCreditId, final String body, final LineOfCreditCommandWrapperBuilder builder) {
        final LineOfCredit loc = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        if (!loc.getClient().getId().equals(clientId)) {
            throw new LineOfCreditNotFoundException(lineOfCreditId);
        }
        return this.serializer
                .serialize(this.commandService.logCommandSource(builder.withJson(body == null || body.isBlank() ? "{}" : body).build()));
    }
}
