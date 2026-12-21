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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.domain.ActionContext;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.charge.domain.Charge;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSummary;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class EarlyClosureChargeSupportTest {

    private static final LocalDate FORECLOSURE_DATE = LocalDate.of(2026, 6, 1);
    private static final LocalDate MATURITY_DATE = LocalDate.of(2026, 12, 1);

    private final MonetaryCurrency currency = mock(MonetaryCurrency.class);
    private final ConfigurationDomainService configurationDomainService = mock(ConfigurationDomainService.class);

    @BeforeEach
    void setUp() {
        when(currency.getCode()).thenReturn("AED");
        when(currency.getDigitsAfterDecimal()).thenReturn(2);
        when(currency.getCurrencyInMultiplesOf()).thenReturn(0);
        when(currency.toData()).thenReturn(new CurrencyData("AED", "UAE Dirham", 2, 0, "AED", "currency.AED"));
        final MoneyHelper moneyHelper = new MoneyHelper();
        ReflectionTestUtils.setField(moneyHelper, "configurationDomainService", configurationDomainService);
        lenient().when(configurationDomainService.getRoundingMode()).thenReturn(BigDecimal.ROUND_HALF_UP);
        moneyHelper.initialize();
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default", "Asia/Dubai", null));
        ThreadLocalContextUtil.setActionContext(ActionContext.DEFAULT);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, FORECLOSURE_DATE)));
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void vatStoredInsideTheFeeIsMovedToTaxOnce() {
        assertThat(EarlyClosureChargeSupport.vatStoredInFee(new BigDecimal("1050.00"), BigDecimal.ZERO, new BigDecimal("1000.00"),
                new BigDecimal("50.00"))).isEqualByComparingTo("50.00");
        assertThat(EarlyClosureChargeSupport.vatStoredInFee(new BigDecimal("1250.00"), BigDecimal.ZERO, new BigDecimal("1000.00"),
                new BigDecimal("50.00"))).isEqualByComparingTo("50.00");
        assertThat(EarlyClosureChargeSupport.vatStoredInFee(new BigDecimal("1000.00"), new BigDecimal("50.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"))).isEqualByComparingTo("0");
    }

    @Test
    void capIsTheLowerOfOnePercentAndTenThousand() {
        assertThat(EarlyClosureChargeSupport.maximumAmount(currency, new BigDecimal("50000.00"))).isEqualByComparingTo("500.00");
        assertThat(EarlyClosureChargeSupport.maximumAmount(currency, new BigDecimal("1500000.00"))).isEqualByComparingTo("10000.00");
        assertThat(EarlyClosureChargeSupport.maximumAmount(currency, BigDecimal.ZERO)).isEqualByComparingTo("0");
    }

    @Test
    void requestedAmountMayBeLowerThanTheCapAndZeroWaives() {
        final BigDecimal cap = new BigDecimal("500.00");
        assertThat(EarlyClosureChargeSupport.resolveAmount(currency, null, cap)).isEqualByComparingTo("500.00");
        assertThat(EarlyClosureChargeSupport.resolveAmount(currency, new BigDecimal("125.50"), cap)).isEqualByComparingTo("125.50");
        assertThat(EarlyClosureChargeSupport.resolveAmount(currency, BigDecimal.ZERO, cap)).isEqualByComparingTo("0.00");
    }

    @Test
    void requestedAmountAboveTheCapOrNegativeIsRejected() {
        final BigDecimal cap = new BigDecimal("500.00");
        assertThatThrownBy(() -> EarlyClosureChargeSupport.resolveAmount(currency, new BigDecimal("500.01"), cap))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
        assertThatThrownBy(() -> EarlyClosureChargeSupport.resolveAmount(currency, new BigDecimal("-1"), cap))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
    }

    @Test
    void feeRemovedAtCreationIsNotChargedOnForeclosure() {
        final Charge productCharge = productCharge("Early Settlement Fee");
        final LoanCharge removed = loanCharge(productCharge, FORECLOSURE_DATE, "500.00");
        when(removed.isActive()).thenReturn(false);
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("50000.00"), List.of(removed));

        final EarlyClosureChargeSupport.Preview preview = EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE);

        assertThat(preview.applicable()).isFalse();
        assertThat(preview.amountToAdd()).isEqualByComparingTo("0");

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, null);

        verify(loan, never()).addLoanCharge(any(LoanCharge.class));
    }

    @Test
    void earlyForeclosurePreviewsTheCapWhenTheProductChargeIsNotYetOnTheLoan() {
        final Loan loan = loanWithEarlySettlementCharge(new BigDecimal("50000.00"), List.of());

        final EarlyClosureChargeSupport.Preview preview = EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE);

        assertThat(preview.applicable()).isTrue();
        assertThat(preview.alreadyApplied()).isFalse();
        assertThat(preview.maxAmount()).isEqualByComparingTo("500.00");
        assertThat(preview.quotedAmount()).isEqualByComparingTo("500.00");
        assertThat(preview.amountToAdd()).isEqualByComparingTo("500.00");
    }

    @Test
    void onOrAfterMaturityDoesNotPreviewACharge() {
        final Loan loan = loanWithEarlySettlementCharge(new BigDecimal("50000.00"), List.of());

        assertThat(EarlyClosureChargeSupport.preview(loan, MATURITY_DATE).applicable()).isFalse();
        assertThat(EarlyClosureChargeSupport.preview(loan, MATURITY_DATE.plusDays(1)).applicable()).isFalse();
    }

    @Test
    void productWithoutAnEarlySettlementChargeDoesNotPreviewOne() {
        final Loan loan = loanWithCharge("Processing Fee", new BigDecimal("50000.00"), List.of());

        assertThat(EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE).applicable()).isFalse();
    }

    @Test
    void chargeAlreadyDueOnTheForeclosureDateIsNotAddedAgain() {
        final Charge productCharge = productCharge("Early Settlement Fee");
        final LoanCharge existing = loanCharge(productCharge, FORECLOSURE_DATE, "500.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("50000.00"), List.of(existing));

        final EarlyClosureChargeSupport.Preview preview = EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE);

        assertThat(preview.alreadyApplied()).isTrue();
        assertThat(preview.quotedAmount()).isEqualByComparingTo("500.00");
        assertThat(preview.amountToAdd()).isEqualByComparingTo("0");

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, null);
        verify(loan, never()).addLoanCharge(any());
    }

    @Test
    void chargeDueOnAnotherDateIsNotAddedAgain() {
        final Charge productCharge = productCharge("Early Closure Fee");
        final LocalDate earlierDueDate = FORECLOSURE_DATE.minusMonths(1);
        final LoanCharge existing = loanCharge(productCharge, earlierDueDate, "1000.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("100000.00"), List.of(existing));

        final EarlyClosureChargeSupport.Preview preview = EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE);

        assertThat(preview.alreadyApplied()).isTrue();
        assertThat(preview.quotedAmount()).isEqualByComparingTo("1000.00");
        assertThat(preview.amountToAdd()).isEqualByComparingTo("0");

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, null);
        verify(loan, never()).addLoanCharge(any());
        verify(existing, never()).update(any(), any(), any());
    }

    @Test
    void chargeDueAfterTheForeclosureDateIsMovedInsteadOfAddedAgain() {
        final Charge productCharge = productCharge("Early Closure Fee");
        final LocalDate laterDueDate = FORECLOSURE_DATE.plusMonths(1);
        final LoanCharge existing = loanCharge(productCharge, laterDueDate, "1000.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("100000.00"), List.of(existing));

        final EarlyClosureChargeSupport.Preview preview = EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE);

        assertThat(preview.alreadyApplied()).isTrue();
        assertThat(preview.quotedAmount()).isEqualByComparingTo("1000.00");
        assertThat(preview.amountToAdd()).isEqualByComparingTo("1000.00");

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, null);
        verify(loan, never()).addLoanCharge(any());
        verify(existing).update(isNull(), eq(FORECLOSURE_DATE), isNull());
    }

    @Test
    void changingTheDateAndTheAmountReplacesTheExistingChargeOnce() {
        final Charge productCharge = productCharge("Early Closure Fee");
        final LoanCharge existing = loanCharge(productCharge, FORECLOSURE_DATE.minusDays(10), "1000.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("100000.00"), List.of(existing));

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, new BigDecimal("400.00"));

        verify(existing).setActive(false);
        verify(loan).addLoanCharge(any(LoanCharge.class));
    }

    @Test
    void waiveRemovesAnUnpaidChargeDueOnAnotherDate() {
        final Charge productCharge = productCharge("Early Closure Fee");
        final LoanCharge existing = loanCharge(productCharge, FORECLOSURE_DATE.minusDays(10), "1000.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("100000.00"), List.of(existing));

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, BigDecimal.ZERO);

        verify(existing).setActive(false);
        verify(loan, never()).addLoanCharge(any());
    }

    @Test
    void waiveDoesNotCreateACharge() {
        final Loan loan = loanWithEarlySettlementCharge(new BigDecimal("50000.00"), List.of());

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, BigDecimal.ZERO);

        verify(loan, never()).addLoanCharge(any());
    }

    @Test
    void applyAddsOneFlatChargeForTheRequestedAmount() {
        final Loan loan = loanWithEarlySettlementCharge(new BigDecimal("50000.00"), List.of());

        EarlyClosureChargeSupport.apply(loan, FORECLOSURE_DATE, new BigDecimal("200.00"));

        verify(loan).addLoanCharge(any(LoanCharge.class));
    }

    @Test
    void omittedFeeInChargesArrayWritesAnInactiveMarker() {
        final Charge productCharge = earlySettlementDefinition();
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("50000.00"), List.of());
        when(loan.getLoanCharges()).thenReturn(null);
        when(loan.getExpectedDisbursedOnLocalDate()).thenReturn(FORECLOSURE_DATE);

        EarlyClosureChargeSupport.recordOmission(loan, commandWithCharges("[{\"chargeId\":99}]"));

        verify(loan).attachUnprocessedCharge(any(LoanCharge.class));
    }

    @Test
    void missingChargesArrayDoesNotWriteAMarker() {
        final Loan loan = loanWithEarlySettlementCharge(new BigDecimal("50000.00"), List.of());
        when(loan.getLoanCharges()).thenReturn(null);

        EarlyClosureChargeSupport.recordOmission(loan, commandWithoutCharges());

        verify(loan, never()).attachUnprocessedCharge(any());
        assertThat(EarlyClosureChargeSupport.preview(loan, FORECLOSURE_DATE).applicable()).isTrue();
    }

    @Test
    void chargesArrayThatStillIncludesTheFeeDoesNotWriteAMarker() {
        final Charge productCharge = earlySettlementDefinition();
        final LoanCharge existing = loanCharge(productCharge, FORECLOSURE_DATE, "500.00");
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("50000.00"), List.of(existing));
        when(loan.getLoanCharges()).thenReturn(List.of(existing));

        EarlyClosureChargeSupport.recordOmission(loan, commandWithCharges("[{\"chargeId\":42}]"));

        verify(loan, never()).attachUnprocessedCharge(any());
    }

    @Test
    void productWithoutTheFeeDoesNotWriteAMarker() {
        final Loan loan = loanWithCharge("Processing Fee", new BigDecimal("50000.00"), List.of());

        EarlyClosureChargeSupport.recordOmission(loan, commandWithCharges("[]"));

        verify(loan, never()).attachUnprocessedCharge(any());
    }

    @Test
    void emptyChargesArrayIsTreatedAsAnExplicitOmission() {
        final Charge productCharge = earlySettlementDefinition();
        final Loan loan = loanWithCharge(productCharge, new BigDecimal("50000.00"), List.of());
        when(loan.getLoanCharges()).thenReturn(null);
        when(loan.getExpectedDisbursedOnLocalDate()).thenReturn(FORECLOSURE_DATE);

        EarlyClosureChargeSupport.recordOmission(loan, commandWithCharges("[]"));

        verify(loan).attachUnprocessedCharge(any(LoanCharge.class));
    }

    private Loan loanWithEarlySettlementCharge(final BigDecimal principalOutstanding, final List<LoanCharge> loanCharges) {
        return loanWithCharge(productCharge("Early Settlement Fee"), principalOutstanding, loanCharges);
    }

    private Loan loanWithCharge(final String chargeName, final BigDecimal principalOutstanding, final List<LoanCharge> loanCharges) {
        return loanWithCharge(productCharge(chargeName), principalOutstanding, loanCharges);
    }

    private Loan loanWithCharge(final Charge productCharge, final BigDecimal principalOutstanding, final List<LoanCharge> loanCharges) {
        final LoanProduct product = mock(LoanProduct.class);
        when(product.getCharges()).thenReturn(List.of(productCharge));
        final LoanSummary summary = mock(LoanSummary.class);
        when(summary.getTotalPrincipalOutstanding()).thenReturn(principalOutstanding);
        final Loan loan = mock(Loan.class);
        when(loan.getCurrency()).thenReturn(currency);
        when(loan.getLoanProduct()).thenReturn(product);
        when(loan.getSummary()).thenReturn(summary);
        when(loan.getMaturityDate()).thenReturn(MATURITY_DATE);
        when(loan.getCharges()).thenReturn(loanCharges);
        lenient().when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of());
        lenient().when(loan.isFactorRateEnabled()).thenReturn(false);
        return loan;
    }

    private Charge productCharge(final String name) {
        final Charge charge = mock(Charge.class);
        when(charge.getId()).thenReturn(42L);
        when(charge.getName()).thenReturn(name);
        when(charge.isActive()).thenReturn(true);
        when(charge.isDeleted()).thenReturn(false);
        when(charge.isPenalty()).thenReturn(false);
        when(charge.isLoanCharge()).thenReturn(true);
        return charge;
    }

    private Charge earlySettlementDefinition() {
        final Charge charge = productCharge("Early Settlement Fee");
        when(charge.getChargeTimeType()).thenReturn(ChargeTimeType.SPECIFIED_DUE_DATE.getValue());
        when(charge.getChargeCalculation()).thenReturn(ChargeCalculationType.FLAT.getValue());
        when(charge.getChargePaymentMode()).thenReturn(0);
        when(charge.getAmount()).thenReturn(new BigDecimal("500.00"));
        return charge;
    }

    private JsonCommand commandWithCharges(final String chargesJson) {
        final JsonCommand command = mock(JsonCommand.class);
        when(command.parameterExists("charges")).thenReturn(true);
        when(command.parsedJson()).thenReturn(JsonParser.parseString("{\"charges\":" + chargesJson + "}"));
        return command;
    }

    private JsonCommand commandWithoutCharges() {
        final JsonCommand command = mock(JsonCommand.class);
        when(command.parameterExists("charges")).thenReturn(false);
        return command;
    }

    private LoanCharge loanCharge(final Charge productCharge, final LocalDate dueDate, final String outstanding) {
        final LoanCharge loanCharge = mock(LoanCharge.class);
        when(loanCharge.isActive()).thenReturn(true);
        when(loanCharge.isWaived()).thenReturn(false);
        when(loanCharge.getCharge()).thenReturn(productCharge);
        when(loanCharge.getDueLocalDate()).thenReturn(dueDate);
        final Money outstandingMoney = Money.of(currency, new BigDecimal(outstanding));
        final Money paid = Money.zero(currency);
        when(loanCharge.getAmountOutstanding(currency)).thenReturn(outstandingMoney);
        when(loanCharge.getAmountPaid(currency)).thenReturn(paid);
        return loanCharge;
    }
}
