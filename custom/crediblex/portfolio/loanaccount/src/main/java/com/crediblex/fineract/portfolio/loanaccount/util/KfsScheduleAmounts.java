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

import java.math.BigDecimal;

/**
 * KFS Section 3 amounts. Instalment Amount matches LMS EMI (Principal + Interest). Late Fee excludes waived and
 * written-off LPI so waived rows print 0.00 and stay out of KFS totals.
 */
public final class KfsScheduleAmounts {

    private KfsScheduleAmounts() {}

    public static BigDecimal installmentAmount(final BigDecimal principal, final BigDecimal interest) {
        return nvl(principal).add(nvl(interest));
    }

    public static BigDecimal lateFee(final BigDecimal charged, final BigDecimal waived, final BigDecimal writtenOff) {
        return nvl(charged).subtract(nvl(waived)).subtract(nvl(writtenOff)).max(BigDecimal.ZERO);
    }

    public static BigDecimal totalRepayable(final BigDecimal principal, final BigDecimal interest) {
        return installmentAmount(principal, interest);
    }

    private static BigDecimal nvl(final BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
