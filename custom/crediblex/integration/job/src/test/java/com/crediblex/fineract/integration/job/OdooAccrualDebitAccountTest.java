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
package com.crediblex.fineract.integration.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.accounting.journalentry.service.LOCAccountingHelper;
import org.junit.jupiter.api.Test;

class OdooAccrualDebitAccountTest {

    private final LOCAccountingHelper locAccountingHelper = mock(LOCAccountingHelper.class);
    private final OdooJournalEntriesSyncJobTasklet tasklet = new OdooJournalEntriesSyncJobTasklet(null, null, null, null, null, null,
            locAccountingHelper, null);

    @Test
    void invoiceFinancingAccruesInterestReceivable() {
        when(locAccountingHelper.isInvoiceFinancingLocLoan(42L)).thenReturn(true);

        assertEquals("100035", tasklet.getAccrualDebitGlCode(42L, "RF"));
    }

    @Test
    void otherProductsKeepTheirAccrualAccount() {
        assertEquals("200084", tasklet.getAccrualDebitGlCode(43L, "RF"));
        assertEquals("100036", tasklet.getAccrualDebitGlCode(43L, "PF"));
        assertEquals("100034", tasklet.getAccrualDebitGlCode(43L, "RBF"));
    }
}
