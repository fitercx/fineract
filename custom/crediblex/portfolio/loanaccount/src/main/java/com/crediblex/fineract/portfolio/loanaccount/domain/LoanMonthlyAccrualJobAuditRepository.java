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
package com.crediblex.fineract.portfolio.loanaccount.domain;

import com.crediblex.fineract.portfolio.loc.data.LocProductType;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface LoanMonthlyAccrualJobAuditRepository extends JpaRepository<LoanMonthlyAccrualJobAudit, Long> {

    /**
     * Find all loan monthly accrual audit records that have not been posted to Odoo yet. These records need journal
     * entries to be created and posted.
     *
     * <p>
     * Accruals of Receivable Non-Recourse (Factoring) and Invoice Financing LOC loans are excluded (not posted to Odoo
     * yet). They stay {@code postedToOdoo = false} so a future backfill can pick them up. This list is kept separate
     * from {@link LocProductType#odooExcludedTypes()} because journal sync and monthly accrual posting are enabled per
     * type independently.
     * </p>
     *
     * @return List of unposted accrual audit records
     */
    default List<LoanMonthlyAccrualJobAudit> findUnpostedAccruals() {
        return findUnpostedAccrualsExcludingLocProductTypes(
                List.of(LocProductType.RECEIVABLE_NON_RECOURSE, LocProductType.RECEIVABLE_INVOICE_FINANCING));
    }

    @Query("""
            SELECT lmaja FROM LoanMonthlyAccrualJobAudit lmaja
            WHERE lmaja.postedToOdoo = false
              AND NOT EXISTS (
                  SELECT params.id FROM LoanLineOfCreditParams params
                  WHERE params.loan.id = lmaja.loanId
                    AND params.lineOfCredit.productType IN :excludedProductTypes
              )
            ORDER BY lmaja.generatedOnDate ASC
            """)
    List<LoanMonthlyAccrualJobAudit> findUnpostedAccrualsExcludingLocProductTypes(
            @Param("excludedProductTypes") Collection<LocProductType> excludedProductTypes);
}
