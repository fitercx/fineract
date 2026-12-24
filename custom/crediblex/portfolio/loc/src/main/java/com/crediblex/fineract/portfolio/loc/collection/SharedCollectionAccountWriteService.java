package com.crediblex.fineract.portfolio.loc.collection;

import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCredit;
import com.crediblex.fineract.portfolio.loc.domain.LineOfCreditRepositoryWrapper;
import com.crediblex.fineract.portfolio.savings.collection.SharedCollectionLedger;
import com.crediblex.fineract.portfolio.savings.collection.SharedCollectionLedger.EntryType;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsApplicationProcessWritePlatformService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opens shared collection accounts and moves money between "unallocated" and a drawdown's reserve. Receivable LOCs get
 * one account per approved buyer; payable LOCs get one account for the whole LOC.
 */
@Service
@RequiredArgsConstructor
public class SharedCollectionAccountWriteService {

    private static final String RECEIVABLE_PRODUCT = "RDA";
    private static final String PAYABLE_PRODUCT = "PDA";

    private final LineOfCreditRepositoryWrapper lineOfCreditRepository;
    private final SharedCollectionLedger ledger;
    private final SavingsApplicationProcessWritePlatformService savingsApplicationService;
    private final SavingsAccountWritePlatformService savingsAccountService;
    private final FromJsonHelper fromJsonHelper;
    private final PlatformSecurityContext context;
    private final JdbcTemplate jdbcTemplate;

    @Transactional
    public CommandProcessingResult setEnabled(final Long lineOfCreditId, final JsonCommand command) {
        final LineOfCredit loc = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        final boolean enabled = command.booleanPrimitiveValueOfParameterNamed("enabled");
        if (enabled) {
            productShortName(loc);
        }
        this.jdbcTemplate.update("UPDATE m_line_of_credit SET shared_collection_enabled = ? WHERE id = ?", enabled, lineOfCreditId);
        return result(loc, lineOfCreditId, Map.of("sharedCollectionEnabled", enabled));
    }

    /** Returns the existing account when there is one, so retries and parallel drawdowns share a single account. */
    @Transactional
    public CommandProcessingResult open(final Long lineOfCreditId, final JsonCommand command) {
        final LineOfCredit loc = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        // Serialises account opening per LOC.
        final Boolean enabled = this.jdbcTemplate.queryForObject(
                "SELECT shared_collection_enabled FROM m_line_of_credit WHERE id = ? FOR UPDATE", Boolean.class, lineOfCreditId);
        if (!Boolean.TRUE.equals(enabled)) {
            throw rule("not.enabled", "Shared collection accounts are not enabled for line of credit " + lineOfCreditId);
        }
        final Long buyerId = resolveBuyer(loc, command.longValueOfParameterNamed("approvedBuyerId"));
        final List<Long> existing = buyerId == null
                ? this.jdbcTemplate.queryForList("SELECT savings_account_id FROM m_loc_collection_account"
                        + " WHERE line_of_credit_id = ? AND approved_buyer_id IS NULL", Long.class, lineOfCreditId)
                : this.jdbcTemplate.queryForList("SELECT savings_account_id FROM m_loc_collection_account"
                        + " WHERE line_of_credit_id = ? AND approved_buyer_id = ?", Long.class, lineOfCreditId, buyerId);
        final Long savingsId = existing.isEmpty() ? createSavingsAccount(loc) : existing.get(0);
        if (existing.isEmpty()) {
            this.jdbcTemplate.update(
                    "INSERT INTO m_loc_collection_account (line_of_credit_id, approved_buyer_id, savings_account_id) VALUES (?, ?, ?)",
                    lineOfCreditId, buyerId, savingsId);
        }
        return result(loc, savingsId, Map.of("savingsAccountId", savingsId, "created", existing.isEmpty()));
    }

    /**
     * Reserves unallocated money for drawdowns. Repeating a request with the same {@code requestKey} changes nothing.
     */
    @Transactional
    public CommandProcessingResult allocate(final Long lineOfCreditId, final JsonCommand command) {
        final LineOfCredit loc = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        final Long savingsId = lockAccountOfLoc(lineOfCreditId, command);
        final String requestKey = command.stringValueOfParameterNamed("requestKey");
        if (requestKey == null || requestKey.isBlank()) {
            throw rule("request.key.required", "requestKey is required");
        }
        final JsonElement body = command.parsedJson();
        final JsonArray allocations = body.getAsJsonObject().getAsJsonArray("allocations");
        if (allocations == null || allocations.isEmpty()) {
            throw rule("allocations.required", "At least one allocation is required");
        }
        for (final JsonElement element : allocations) {
            final JsonObject line = element.getAsJsonObject();
            final Long loanId = line.get("loanId").getAsLong();
            final BigDecimal amount = positive(line.get("amount").getAsBigDecimal());
            final LocalDate valueDate = line.has("valueDate") && !line.get("valueDate").isJsonNull()
                    ? LocalDate.parse(line.get("valueDate").getAsString())
                    : DateUtils.getBusinessLocalDate();
            move(savingsId, loanId, amount, valueDate, EntryType.ALLOCATE, requestKey + ":" + loanId);
        }
        this.ledger.assertCovered(savingsId);
        return result(loc, savingsId, Map.of("savingsAccountId", savingsId));
    }

    @Transactional
    public CommandProcessingResult release(final Long lineOfCreditId, final JsonCommand command) {
        final LineOfCredit loc = this.lineOfCreditRepository.findOneWithNotFoundDetection(lineOfCreditId);
        final Long savingsId = lockAccountOfLoc(lineOfCreditId, command);
        final String requestKey = command.stringValueOfParameterNamed("requestKey");
        if (requestKey == null || requestKey.isBlank()) {
            throw rule("request.key.required", "requestKey is required");
        }
        final JsonObject body = command.parsedJson().getAsJsonObject();
        final Long loanId = body.get("loanId").getAsLong();
        final BigDecimal amount = positive(body.get("amount").getAsBigDecimal());
        move(savingsId, loanId, amount.negate(), DateUtils.getBusinessLocalDate(), EntryType.RELEASE, requestKey + ":" + loanId);
        this.ledger.assertCovered(savingsId);
        return result(loc, savingsId, Map.of("savingsAccountId", savingsId));
    }

    private void move(final Long savingsId, final Long loanId, final BigDecimal signedAmount, final LocalDate valueDate,
            final EntryType type, final String key) {
        final Integer linked = this.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM m_portfolio_account_associations"
                        + " WHERE linked_savings_account_id = ? AND loan_account_id = ? AND association_type_enum = 1",
                Integer.class, savingsId, loanId);
        if (linked == null || linked == 0) {
            throw rule("loan.not.linked", "Loan " + loanId + " does not use shared account " + savingsId);
        }
        final List<BigDecimal> earlier = this.jdbcTemplate.queryForList("SELECT amount FROM m_loc_collection_reserve WHERE request_key = ?",
                BigDecimal.class, key);
        if (earlier.isEmpty()) {
            this.ledger.record(savingsId, loanId, signedAmount, valueDate, type, null, key, this.context.authenticatedUser().getId());
        } else if (earlier.get(0).compareTo(signedAmount) != 0) {
            throw rule("request.key.reused", "requestKey was already used with a different amount for loan " + loanId);
        }
    }

    private Long lockAccountOfLoc(final Long lineOfCreditId, final JsonCommand command) {
        final Long savingsId = command.longValueOfParameterNamed("savingsAccountId");
        final Integer owned = this.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM m_loc_collection_account WHERE line_of_credit_id = ? AND savings_account_id = ?", Integer.class,
                lineOfCreditId, savingsId);
        if (owned == null || owned == 0 || !this.ledger.lockIfShared(savingsId)) {
            throw rule("account.not.found",
                    "Savings account " + savingsId + " is not a shared account of line of credit " + lineOfCreditId);
        }
        return savingsId;
    }

    private Long resolveBuyer(final LineOfCredit loc, final Long buyerId) {
        if (loc.getProductType().isPayable()) {
            return null;
        }
        if (buyerId == null) {
            throw rule("buyer.required", "approvedBuyerId is required for a receivable line of credit");
        }
        if (loc.getApprovedBuyers().stream().noneMatch(buyer -> buyerId.equals(buyer.getId()))) {
            throw rule("buyer.not.on.loc", "Buyer " + buyerId + " is not approved on line of credit " + loc.getId());
        }
        return buyerId;
    }

    private Long createSavingsAccount(final LineOfCredit loc) {
        final Long clientId = loc.getClient().getId();
        final String shortName = productShortName(loc);
        final List<Long> products = this.jdbcTemplate.queryForList("SELECT id FROM m_savings_product WHERE short_name = ?", Long.class,
                shortName);
        if (products.size() != 1) {
            throw rule("product.not.found", "Expected one savings product with short name " + shortName + ", found " + products.size());
        }
        final String openingDate = openingDate(loc).toString();

        final JsonObject application = dated("submittedOnDate", openingDate);
        application.addProperty("clientId", clientId);
        application.addProperty("productId", products.get(0));
        final Long savingsId = this.savingsApplicationService.submitApplication(savingsCommand(application, null, clientId)).getSavingsId();
        this.savingsApplicationService.approveApplication(savingsId,
                savingsCommand(dated("approvedOnDate", openingDate), savingsId, clientId));
        this.savingsAccountService.activate(savingsId, savingsCommand(dated("activatedOnDate", openingDate), savingsId, clientId));
        return savingsId;
    }

    /** Opens as of the LOC activation, so backdated disbursements and receipts are accepted. */
    private static LocalDate openingDate(final LineOfCredit loc) {
        final LocalDate today = DateUtils.getBusinessLocalDate();
        final LocalDate locActivation = loc.getLineOfCreditStateChange().getActivateOnDate();
        final LocalDate clientActivation = loc.getClient().getActivationDate();
        LocalDate opening = locActivation == null || locActivation.isAfter(today) ? today : locActivation;
        if (clientActivation != null && opening.isBefore(clientActivation)) {
            opening = clientActivation;
        }
        return opening;
    }

    private static String productShortName(final LineOfCredit loc) {
        final LocProductType type = loc.getProductType();
        if (type.isPayable()) {
            return PAYABLE_PRODUCT;
        }
        if (type.isReceivable()) {
            return RECEIVABLE_PRODUCT;
        }
        throw rule("loc.type.not.supported", "Shared collection accounts support standard receivable and payable lines of credit only");
    }

    private static JsonObject dated(final String dateField, final String date) {
        final JsonObject json = new JsonObject();
        json.addProperty("locale", "en");
        json.addProperty("dateFormat", "yyyy-MM-dd");
        json.addProperty(dateField, date);
        return json;
    }

    private JsonCommand savingsCommand(final JsonObject json, final Long savingsId, final Long clientId) {
        final String body = json.toString();
        return JsonCommand.from(body, this.fromJsonHelper.parse(body), this.fromJsonHelper, "SAVINGSACCOUNT", savingsId, null, null,
                clientId, null, savingsId, null, null, null, null, null, null, null);
    }

    private static BigDecimal positive(final BigDecimal amount) {
        if (amount.signum() <= 0) {
            throw rule("amount.must.be.positive", "Amount must be greater than zero");
        }
        return amount;
    }

    private static CommandProcessingResult result(final LineOfCredit loc, final Long entityId, final Map<String, Object> changes) {
        return new CommandProcessingResultBuilder().withEntityId(entityId).withClientId(loc.getClient().getId())
                .withOfficeId(loc.getClient().getOffice().getId()).with(changes).build();
    }

    private static GeneralPlatformDomainRuleException rule(final String code, final String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loc.collection." + code, message);
    }
}
