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

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class KfsScheduleAmountsTest {

    @Test
    void installmentAmountIsPrincipalPlusInterest() {
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("3254.74"), new BigDecimal("265.23")))
                .isEqualByComparingTo("3519.97");
    }

    @Test
    void rbfInstallmentIgnoresFeeAndTax() {
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("3204.14"), new BigDecimal("315.83"), new BigDecimal("10.00"),
                new BigDecimal("10.00"), "RBF")).isEqualByComparingTo("3519.97");
    }

    @Test
    void invoiceAndPayablesInstallmentsStayPrincipalPlusInterest() {
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("8000.00"), new BigDecimal("355.07"), BigDecimal.ZERO,
                BigDecimal.ZERO, "INVOICE_DISCOUNTING")).isEqualByComparingTo("8355.07");
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("8000.00"), new BigDecimal("355.07"), BigDecimal.ZERO,
                BigDecimal.ZERO, "PAYABLES_FINANCE")).isEqualByComparingTo("8355.07");
    }

    @Test
    void factorRateInstallmentIncludesFeeAndTax() {
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("1650.78"), BigDecimal.ZERO, new BigDecimal("15769.80"),
                new BigDecimal("9.22"), "FACTOR_RATE")).isEqualByComparingTo("17429.80");
    }

    @Test
    void receivableLocInstallmentIncludesFeeAndTax() {
        assertThat(KfsScheduleAmounts.installmentAmount(new BigDecimal("7857.91"), BigDecimal.ZERO, new BigDecimal("834.08"),
                new BigDecimal("43.90"), "FACTOR_RATE")).isEqualByComparingTo("8735.89");
    }

    @Test
    void fullyWaivedLpiPrintsZeroLateFee() {
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("2.68"), new BigDecimal("2.68"), BigDecimal.ZERO))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void partialWaiveKeepsOnlyUnwaivedLateFee() {
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("7437.76"), new BigDecimal("7277.80"), BigDecimal.ZERO))
                .isEqualByComparingTo("159.96");
    }

    @Test
    void writtenOffLpiIsExcludedFromLateFee() {
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("45.56"), BigDecimal.ZERO, new BigDecimal("45.56")))
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("45.56"), new BigDecimal("10.00"), new BigDecimal("5.56")))
                .isEqualByComparingTo("30.00");
    }

    @Test
    void nullPenaltyAmountsAreTreatedAsZero() {
        assertThat(KfsScheduleAmounts.lateFee(null, null, null)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(KfsScheduleAmounts.installmentAmount(null, null, null, null, "FACTOR_RATE")).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(KfsScheduleAmounts.installmentAmount(null, null)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void unwaivedLpiRemainsOnLateFee() {
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("45.56"), BigDecimal.ZERO, BigDecimal.ZERO)).isEqualByComparingTo("45.56");
    }
}
