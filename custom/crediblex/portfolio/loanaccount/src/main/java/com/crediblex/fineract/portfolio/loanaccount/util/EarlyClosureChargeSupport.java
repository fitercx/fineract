/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package com.crediblex.fineract.portfolio.loanaccount.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.charge.domain.Charge;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleProcessingWrapper;

/**
 * Applies the product early-settlement fee during loan foreclosure.
 * <p>
 * The fee is the lower of 1% of outstanding principal and 10,000. Ops may submit a lower amount, including zero to
 * waive it. The foreclosure template previews the fee without saving it. Submit persists one specified-due-date charge
 * on the foreclosure date so the settlement quote and the schedule both include it. An unpaid charge of the same
 * definition is reused whichever date it is due on. Changing the foreclosure date does not add a second fee.
 */
public final class EarlyClosureChargeSupport {

    public static final BigDecimal PERCENT = BigDecimal.ONE;
    public static final BigDecimal ABSOLUTE_CAP = new BigDecimal("10000");
    public static final String REQUEST_PARAM = "earlyClosureChargeAmount";

    private EarlyClosureChargeSupport() {}

    /**
     * Quote for the foreclosure template. {@link Preview#amountToAdd()} is the part of the fee that the foreclosure
     * quote has not already counted and that must be added to the settlement total. {@link Preview#quotedAmount()} is
     * the early-settlement amount for this closure. A charge due on or before the selected date is already in the
     * quote, so nothing is added. A charge due after that date is not in the quote yet, so its outstanding is added
     * once.
     */
    public record Preview(boolean applicable, Long chargeId, BigDecimal maxAmount, BigDecimal quotedAmount, BigDecimal amountToAdd,
            boolean alreadyApplied) {

        public static Preview none() {
            return new Preview(false, null, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, false);
        }
    }

    public static Preview preview(final Loan loan, final LocalDate transactionDate) {
        final Optional<Charge> charge = findProductCharge(loan);
        if (charge.isEmpty() || !isBeforeMaturity(loan, transactionDate)) {
            return Preview.none();
        }
        final MonetaryCurrency currency = loan.getCurrency();
        final BigDecimal maxAmount = maximumAmount(currency, outstandingPrincipal(loan));
        if (maxAmount.signum() <= 0) {
            return Preview.none();
        }
        final List<LoanCharge> existingCharges = collectableCharges(loan, charge.get());
        if (existingCharges.isEmpty()) {
            // A row that is not collectable was removed or waived. Do not put the product fee back.
            // No row at all still auto-applies, which is the LMS-141 path for loans that never had the fee.
            if (hasEarlySettlementChargeRow(loan, charge.get())) {
                return Preview.none();
            }
            return new Preview(true, charge.get().getId(), maxAmount, maxAmount, maxAmount, false);
        }
        final BigDecimal quotedAmount = scale(currency, sumOutstanding(currency, existingCharges));
        final BigDecimal amountToAdd = scale(currency, sumOutstandingDueAfter(currency, existingCharges, transactionDate));
        return new Preview(true, charge.get().getId(), maxAmount, quotedAmount, amountToAdd, true);
    }

    /**
     * Persists the early-settlement fee onto {@code loan} before foreclosure settlement. A null request uses the cap.
     * Zero waives an unpaid fee already on the loan. A fee already on the loan, on any due date, is kept or moved onto
     * the foreclosure date. It is not added a second time.
     */
    public static void apply(final Loan loan, final LocalDate transactionDate, final BigDecimal requestedAmount) {
        final Preview preview = preview(loan, transactionDate);
        if (!preview.applicable()) {
            return;
        }
        final Charge charge = findProductCharge(loan).orElse(null);
        if (charge == null) {
            return;
        }
        final MonetaryCurrency currency = loan.getCurrency();
        final BigDecimal amount = resolveAmount(currency, requestedAmount, preview.maxAmount());
        final List<LoanCharge> existingCharges = collectableCharges(loan, charge);
        final List<LoanCharge> unpaid = unpaidCharges(currency, existingCharges);
        if (unpaid.isEmpty()) {
            if (amount.signum() == 0 || hasPayment(currency, existingCharges)) {
                return;
            }
            addFlatCharge(loan, charge, transactionDate, amount);
            return;
        }
        final BigDecimal existingOutstanding = sumOutstanding(currency, unpaid);
        if (sameAmount(currency, existingOutstanding, amount)) {
            moveChargesDueAfterForeclosure(unpaid, transactionDate);
            return;
        }
        if (hasPayment(currency, unpaid)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.foreclosure.early.closure.charge.partially.paid",
                    "Early settlement fee is already partly paid and cannot be changed");
        }
        for (final LoanCharge existing : unpaid) {
            removeUnpaidChargeFromSchedule(loan, existing);
            existing.setActive(false);
        }
        loan.updateLoanSummaryDerivedFields();
        if (amount.signum() > 0) {
            addFlatCharge(loan, charge, transactionDate, amount);
        }
    }

    /**
     * VAT of an early-settlement charge that the schedule stored in the fee column. The foreclosure page would
     * otherwise show that VAT as a second fee. Returns the amount to move from the fee portion into tax. Zero when the
     * tax column already holds it, or when the fee portion has no residual above the charge itself.
     */
    public static BigDecimal vatStoredInFee(final BigDecimal feePortion, final BigDecimal taxPortion, final BigDecimal quotedFee,
            final BigDecimal chargeTax) {
        if (feePortion == null || quotedFee == null || chargeTax == null || chargeTax.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        final BigDecimal bundledInFee = feePortion.subtract(quotedFee);
        if (bundledInFee.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        final BigDecimal alreadyInTax = taxPortion == null ? BigDecimal.ZERO : taxPortion;
        final BigDecimal stillInFee = chargeTax.subtract(alreadyInTax);
        if (stillInFee.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return bundledInFee.min(stillInFee);
    }

    /**
     * Outstanding VAT on early-settlement charges due on or before {@code transactionDate}.
     */
    public static BigDecimal taxOutstandingOnOrBefore(final Loan loan, final LocalDate transactionDate) {
        final Optional<Charge> charge = findProductCharge(loan);
        if (charge.isEmpty() || loan.getCurrency() == null) {
            return BigDecimal.ZERO;
        }
        final MonetaryCurrency currency = loan.getCurrency();
        Money total = Money.zero(currency);
        for (final LoanCharge loanCharge : collectableCharges(loan, charge.get())) {
            final LocalDate dueDate = loanCharge.getDueLocalDate();
            if (dueDate == null || DateUtils.isAfter(dueDate, transactionDate) || !loanCharge.hasTax()) {
                continue;
            }
            total = total.plus(loanCharge.getTaxAmountOutstanding(currency));
        }
        return total.getAmount();
    }

    public static BigDecimal maximumAmount(final MonetaryCurrency currency, final BigDecimal outstandingPrincipal) {
        if (currency == null || outstandingPrincipal == null || outstandingPrincipal.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        final Money onePercent = Money.of(currency, outstandingPrincipal).percentageOf(PERCENT, MoneyHelper.getMathContext());
        final Money absoluteCap = Money.of(currency, ABSOLUTE_CAP);
        return onePercent.isGreaterThan(absoluteCap) ? absoluteCap.getAmount() : onePercent.getAmount();
    }

    public static BigDecimal resolveAmount(final MonetaryCurrency currency, final BigDecimal requestedAmount, final BigDecimal maxAmount) {
        final BigDecimal cap = scale(currency, maxAmount);
        if (requestedAmount == null) {
            return cap;
        }
        final BigDecimal requested = scale(currency, requestedAmount);
        if (requested.signum() < 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.foreclosure.early.closure.charge.negative",
                    "Early settlement fee cannot be negative");
        }
        if (requested.compareTo(cap) > 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.foreclosure.early.closure.charge.above.cap",
                    "Early settlement fee cannot exceed " + cap.toPlainString(), cap);
        }
        return requested;
    }

    /**
     * Loan creation omitted the product early-settlement fee. Store an inactive zero-amount row so foreclosure can tell
     * that omission from a loan that never had the fee and should still auto-apply it. A missing {@code charges} array
     * is not treated as a decline: API and LOS callers that never send product charges keep the LMS-141 auto-apply
     * path.
     */
    public static void recordOmission(final Loan loan, final JsonCommand command) {
        final Optional<Charge> productCharge = findProductCharge(loan);
        if (productCharge.isEmpty()) {
            return;
        }
        if (!requestExplicitlyOmitsCharge(command, productCharge.get())) {
            return;
        }
        if (loan.getLoanCharges() != null && hasEarlySettlementChargeRow(loan, productCharge.get())) {
            return;
        }
        LocalDate dueDate = loan.getExpectedDisbursedOnLocalDate();
        if (dueDate == null) {
            dueDate = loan.getSubmittedOnDate();
        }
        if (dueDate == null) {
            dueDate = DateUtils.getBusinessLocalDate();
        }
        final LoanCharge marker = new LoanCharge(loan, productCharge.get(), BigDecimal.ZERO, BigDecimal.ZERO, null, null, dueDate, null,
                null, BigDecimal.ZERO, ExternalId.empty(), loan.isFactorRateEnabled(), loan.getFactorRate());
        marker.setActive(false);
        marker.setOutstandingAmount(BigDecimal.ZERO);
        loan.attachUnprocessedCharge(marker);
    }

    /**
     * Takes an unpaid early-settlement fee off an active loan and leaves the inactive row in place. Foreclosure then
     * treats the fee as declined instead of adding it again.
     */
    public static void inactivateUnpaid(final Loan loan, final LoanCharge charge) {
        removeUnpaidChargeFromSchedule(loan, charge);
        charge.setActive(false);
        charge.setOutstandingAmount(BigDecimal.ZERO);
        loan.updateLoanSummaryDerivedFields();
    }

    /**
     * True when the create request sent a {@code charges} array that does not include this product charge.
     */
    static boolean requestExplicitlyOmitsCharge(final JsonCommand command, final Charge charge) {
        if (command == null || charge == null || charge.getId() == null || !command.parameterExists("charges")) {
            return false;
        }
        final JsonElement parsed = command.parsedJson();
        if (parsed == null || !parsed.isJsonObject()) {
            return false;
        }
        final JsonElement chargesElement = parsed.getAsJsonObject().get("charges");
        if (chargesElement == null || !chargesElement.isJsonArray()) {
            return false;
        }
        final JsonArray charges = chargesElement.getAsJsonArray();
        for (final JsonElement item : charges) {
            if (item == null || !item.isJsonObject()) {
                continue;
            }
            final JsonObject chargeJson = item.getAsJsonObject();
            if (chargeJson.has("chargeId") && !chargeJson.get("chargeId").isJsonNull()
                    && charge.getId().equals(chargeJson.get("chargeId").getAsLong())) {
                return false;
            }
        }
        return true;
    }

    public static boolean isEarlySettlementCharge(final Charge charge) {
        if (charge == null || !charge.isActive() || charge.isDeleted() || charge.isPenalty() || !charge.isLoanCharge()) {
            return false;
        }
        final String name = charge.getName();
        if (name == null) {
            return false;
        }
        final String lowerName = name.toLowerCase();
        return lowerName.contains("foreclosure") || lowerName.contains("early settlement") || lowerName.contains("prepayment")
                || lowerName.contains("early closure");
    }

    private static boolean hasEarlySettlementChargeRow(final Loan loan, final Charge charge) {
        if (loan.getCharges() == null || charge.getId() == null) {
            return false;
        }
        for (final LoanCharge loanCharge : loan.getCharges()) {
            if (loanCharge != null && loanCharge.getCharge() != null && charge.getId().equals(loanCharge.getCharge().getId())) {
                return true;
            }
        }
        return false;
    }

    private static Optional<Charge> findProductCharge(final Loan loan) {
        if (loan == null || loan.getLoanProduct() == null || loan.getLoanProduct().getCharges() == null) {
            return Optional.empty();
        }
        return loan.getLoanProduct().getCharges().stream().filter(EarlyClosureChargeSupport::isEarlySettlementCharge).findFirst();
    }

    private static boolean isBeforeMaturity(final Loan loan, final LocalDate transactionDate) {
        final LocalDate maturityDate = loan.getMaturityDate();
        return transactionDate != null && maturityDate != null && transactionDate.isBefore(maturityDate);
    }

    private static BigDecimal outstandingPrincipal(final Loan loan) {
        if (loan.getSummary() == null || loan.getSummary().getTotalPrincipalOutstanding() == null) {
            return BigDecimal.ZERO;
        }
        return loan.getSummary().getTotalPrincipalOutstanding();
    }

    /**
     * Active early-settlement charges of this definition, whichever date they are due on.
     */
    private static List<LoanCharge> collectableCharges(final Loan loan, final Charge charge) {
        final List<LoanCharge> matches = new ArrayList<>();
        if (loan.getCharges() == null || charge.getId() == null) {
            return matches;
        }
        for (final LoanCharge loanCharge : loan.getCharges()) {
            if (loanCharge == null || !loanCharge.isActive() || loanCharge.isWaived() || loanCharge.getCharge() == null) {
                continue;
            }
            if (!charge.getId().equals(loanCharge.getCharge().getId()) || loanCharge.getDueLocalDate() == null) {
                continue;
            }
            matches.add(loanCharge);
        }
        return matches;
    }

    private static List<LoanCharge> unpaidCharges(final MonetaryCurrency currency, final List<LoanCharge> charges) {
        final List<LoanCharge> unpaid = new ArrayList<>();
        for (final LoanCharge charge : charges) {
            if (charge.getAmountOutstanding(currency).isGreaterThanZero()) {
                unpaid.add(charge);
            }
        }
        return unpaid;
    }

    private static boolean hasPayment(final MonetaryCurrency currency, final List<LoanCharge> charges) {
        for (final LoanCharge charge : charges) {
            if (charge.getAmountPaid(currency).isGreaterThanZero()) {
                return true;
            }
        }
        return false;
    }

    private static BigDecimal sumOutstandingDueAfter(final MonetaryCurrency currency, final List<LoanCharge> charges,
            final LocalDate transactionDate) {
        Money total = Money.zero(currency);
        for (final LoanCharge charge : charges) {
            final LocalDate dueDate = charge.getDueLocalDate();
            if (dueDate != null && DateUtils.isAfter(dueDate, transactionDate)) {
                total = total.plus(charge.getAmountOutstanding(currency));
            }
        }
        return total.getAmount();
    }

    /**
     * A charge due after the foreclosure date would be dropped by the schedule rewrite. Move it onto the foreclosure
     * date so the one fee is still collected. Charges already due on or before that date stay where they are.
     */
    private static void moveChargesDueAfterForeclosure(final List<LoanCharge> charges, final LocalDate transactionDate) {
        for (final LoanCharge existing : charges) {
            final LocalDate dueDate = existing.getDueLocalDate();
            if (dueDate != null && DateUtils.isAfter(dueDate, transactionDate)) {
                existing.update(null, transactionDate, null);
            }
        }
    }

    private static BigDecimal sumOutstanding(final MonetaryCurrency currency, final List<LoanCharge> charges) {
        Money total = Money.zero(currency);
        for (final LoanCharge charge : charges) {
            total = total.plus(charge.getAmountOutstanding(currency));
        }
        return total.getAmount();
    }

    private static void addFlatCharge(final Loan loan, final Charge charge, final LocalDate dueDate, final BigDecimal amount) {
        final LoanCharge loanCharge = new LoanCharge(loan, charge, BigDecimal.ZERO, amount, ChargeTimeType.SPECIFIED_DUE_DATE,
                ChargeCalculationType.FLAT, dueDate, null, null, BigDecimal.ZERO, ExternalId.empty(), loan.isFactorRateEnabled(),
                loan.getFactorRate());
        loan.addLoanCharge(loanCharge);
    }

    /**
     * Takes an unpaid early-settlement charge off the installment that currently holds it. VAT stored in that
     * installment's fee, rather than its tax column, is removed with the fee so a replaced charge is not collected
     * twice.
     */
    private static void removeUnpaidChargeFromSchedule(final Loan loan, final LoanCharge charge) {
        final LocalDate dueDate = charge.getDueLocalDate();
        if (dueDate == null || loan.getRepaymentScheduleInstallments() == null || loan.getRepaymentScheduleInstallments().isEmpty()) {
            return;
        }
        final LoanRepaymentScheduleInstallment installment = LoanRepaymentScheduleProcessingWrapper
                .findInPeriod(dueDate, loan.getRepaymentScheduleInstallments()).orElse(null);
        if (installment == null) {
            return;
        }
        final MonetaryCurrency currency = loan.getCurrency();
        final Money zero = Money.zero(currency);
        final Money feeOutstanding = charge.getAmountOutstanding(currency);
        Money taxOutstanding = zero;
        if (charge.hasTax()) {
            taxOutstanding = charge.getTaxAmountOutstanding(currency);
        }
        final Money taxOnInstallment = installment.getTaxChargesOutstanding(currency);
        final Money taxInTaxColumn = taxOutstanding.isGreaterThan(taxOnInstallment) ? taxOnInstallment : taxOutstanding;
        Money feeRemoval = feeOutstanding.plus(taxOutstanding.minus(taxInTaxColumn));
        final Money installmentFee = installment.getFeeChargesOutstanding(currency);
        if (feeRemoval.isGreaterThan(installmentFee)) {
            feeRemoval = installmentFee;
        }
        if (feeRemoval.isGreaterThanZero() || taxInTaxColumn.isGreaterThanZero()) {
            installment.addToChargePortion(feeRemoval.negated(), zero, zero, taxInTaxColumn.negated(), zero, zero, zero, zero, zero);
        }
    }

    private static BigDecimal scale(final MonetaryCurrency currency, final BigDecimal amount) {
        return Money.of(currency, amount == null ? BigDecimal.ZERO : amount).getAmount();
    }

    private static boolean sameAmount(final MonetaryCurrency currency, final BigDecimal left, final BigDecimal right) {
        return scale(currency, left).compareTo(scale(currency, right)) == 0;
    }
}
