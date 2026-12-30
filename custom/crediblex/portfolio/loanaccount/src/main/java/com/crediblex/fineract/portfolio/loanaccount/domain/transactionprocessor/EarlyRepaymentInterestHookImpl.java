/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package com.crediblex.fineract.portfolio.loanaccount.domain.transactionprocessor;

import com.crediblex.fineract.portfolio.loanaccount.domain.LoanInstallmentInterestSnapshotRepository;
import jakarta.annotation.PostConstruct;
import java.time.LocalDate;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.EarlyRepaymentInterestHook;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.EarlyRepaymentInterestHookRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * CredibleX implementation of {@link EarlyRepaymentInterestHook}.
 * <p>
 * Regular repayment keeps the installment's contractual {@code interestCharged}, including payments made before the due
 * date. Days-based interest reduction applies only on foreclosure, via {@code Loan#fetchLoanForeclosureDetail} and the
 * foreclosure schedule rewrite.
 * <p>
 * {@link #restoreBeforeReprocessing} still restores any historical snapshot written by the previous early-repayment
 * reduction, so undo/reprocess can put the original schedule interest back. New regular repayments do not write
 * snapshots or reduce charged interest.
 */
@Component
public class EarlyRepaymentInterestHookImpl implements EarlyRepaymentInterestHook {

    private final LoanInstallmentInterestSnapshotRepository snapshotRepository;

    @Autowired
    public EarlyRepaymentInterestHookImpl(final LoanInstallmentInterestSnapshotRepository snapshotRepository) {
        this.snapshotRepository = snapshotRepository;
    }

    @PostConstruct
    public void register() {
        EarlyRepaymentInterestHookRegistry.register(this);
    }

    @Override
    public void restoreBeforeReprocessing(final LoanRepaymentScheduleInstallment installment) {
        if (installment == null || installment.getId() == null) {
            return;
        }
        snapshotRepository.findById(installment.getId()).ifPresent(snapshot -> {
            installment.updateInterestCharged(snapshot.getInterestChargedOriginal());
            snapshotRepository.delete(snapshot);
            // Flush the delete immediately so the persistence context does not keep tracking the removed snapshot
            // by assigned installment id during the rest of this reprocessing pass.
            snapshotRepository.flush();
        });
    }

    @Override
    public void reduceForEarlyPayment(final LoanRepaymentScheduleInstallment installment, final LocalDate paymentDate,
            final MonetaryCurrency currency) {
        // Regular repayment, including a payment dated before the due date, keeps full installment interest.
        // Foreclosure prorates interest on its own quote and schedule rewrite.
    }
}
