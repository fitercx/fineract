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
import java.time.LocalDate;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;

/**
 * LMS-136: a payment that would fully settle the loan before the last installment due date is early settlement and
 * follows foreclosure. Partial payments and paying only the current EMI stay regular repayments and keep contractual
 * interest. Days-based interest reduction is applied only on that foreclosure path.
 */
public final class EarlyFullSettlementAsForeclosure {

    public static final BigDecimal AMOUNT_TOLERANCE = new BigDecimal("0.05");

    private EarlyFullSettlementAsForeclosure() {}

    public static LocalDate lastUnpaidInstallmentDueDate(final Loan loan) {
        if (loan == null || loan.getRepaymentScheduleInstallments() == null) {
            return null;
        }
        LocalDate lastDue = null;
        for (final LoanRepaymentScheduleInstallment installment : loan.getRepaymentScheduleInstallments()) {
            if (installment == null || installment.isDownPayment() || installment.isAdditional()
                    || installment.isRecalculatedInterestComponent() || !installment.isNotFullyPaidOff()) {
                continue;
            }
            final LocalDate dueDate = installment.getDueDate();
            if (dueDate != null && (lastDue == null || dueDate.isAfter(lastDue))) {
                lastDue = dueDate;
            }
        }
        return lastDue;
    }

    /**
     * True when {@code transactionDate} is before the last unpaid installment due date and before maturity. Payoff on
     * or after that date stays a regular close (Obligations Met).
     */
    public static boolean isBeforeContractualCloseDate(final Loan loan, final LocalDate transactionDate) {
        if (loan == null || transactionDate == null) {
            return false;
        }
        final LocalDate lastDue = lastUnpaidInstallmentDueDate(loan);
        final LocalDate maturityDate = loan.getMaturityDate();
        if (lastDue != null && !transactionDate.isBefore(lastDue)) {
            return false;
        }
        if (maturityDate != null && !transactionDate.isBefore(maturityDate)) {
            return false;
        }
        return lastDue != null || maturityDate != null;
    }

    public static BigDecimal remainingPrincipal(final Loan loan) {
        if (loan == null || loan.getSummary() == null || loan.getSummary().getTotalPrincipalOutstanding() == null) {
            return BigDecimal.ZERO;
        }
        return loan.getSummary().getTotalPrincipalOutstanding();
    }

    /**
     * True when the entered amount is large enough to close the loan: it covers remaining principal, or it covers the
     * foreclosure quote. A current EMI on a multi-installment loan is smaller than remaining principal and stays a
     * regular repayment.
     */
    public static boolean amountAttemptsEarlyFullSettlement(final Loan loan, final BigDecimal amount,
            final BigDecimal foreclosureAmount) {
        if (amount == null || amount.signum() <= 0) {
            return false;
        }
        if (amountCoversForeclosureQuote(amount, foreclosureAmount)) {
            return true;
        }
        final BigDecimal principal = remainingPrincipal(loan);
        return principal.signum() > 0 && amount.add(AMOUNT_TOLERANCE).compareTo(principal) >= 0;
    }

    public static boolean amountCoversForeclosureQuote(final BigDecimal amount, final BigDecimal foreclosureAmount) {
        return amount != null && foreclosureAmount != null && foreclosureAmount.signum() > 0
                && amount.add(AMOUNT_TOLERANCE).compareTo(foreclosureAmount) >= 0;
    }
}
