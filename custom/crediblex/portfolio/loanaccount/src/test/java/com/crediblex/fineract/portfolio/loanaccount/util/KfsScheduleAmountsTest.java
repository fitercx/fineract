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
    void unwaivedLpiRemainsOnLateFee() {
        assertThat(KfsScheduleAmounts.lateFee(new BigDecimal("45.56"), BigDecimal.ZERO, BigDecimal.ZERO)).isEqualByComparingTo("45.56");
    }

    @Test
    void totalRepayableIsPrincipalPlusInterest() {
        assertThat(KfsScheduleAmounts.totalRepayable(new BigDecimal("20000.00"), new BigDecimal("1119.84")))
                .isEqualByComparingTo("21119.84");
    }
}
