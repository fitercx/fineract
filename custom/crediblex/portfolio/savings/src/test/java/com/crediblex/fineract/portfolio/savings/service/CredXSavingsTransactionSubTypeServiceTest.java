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

package com.crediblex.fineract.portfolio.savings.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.savings.data.CredXSavingsTransactionSubTypeData;
import com.crediblex.fineract.portfolio.savings.domain.CredXSavingsTransactionSubType;
import java.sql.ResultSet;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

@ExtendWith(MockitoExtension.class)
class CredXSavingsTransactionSubTypeServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private CredXSavingsTransactionSubTypeService transactionSubTypeService;

    @Test
    void marksForeclosureRefundOnDepositTransactionOnly() {
        transactionSubTypeService.markForeclosureRefund(21896L);

        verify(jdbcTemplate).update(contains("transaction_type_enum = ?"), eq(CredXSavingsTransactionSubType.FORECLOSURE_REFUND.getValue()),
                eq(21896L), eq(1));
    }

    @Test
    void marksInternalTransferWithdrawalOnlyWhenTheRowIsAWithdrawal() {
        when(jdbcTemplate.update(anyString(), any(), any(), any())).thenReturn(1);

        transactionSubTypeService.markInternalTransferWithdrawal(24840L);

        verify(jdbcTemplate).update(contains("transaction_type_enum = ?"), eq(CredXSavingsTransactionSubType.INTERNAL_TRANSFER.getValue()),
                eq(24840L), eq(2));
        verify(jdbcTemplate, never()).update(anyString(), any(), any(), eq(1));
    }

    @Test
    void marksInternalTransferDepositOnlyWhenTheRowIsADeposit() {
        when(jdbcTemplate.update(anyString(), any(), any(), any())).thenReturn(1);

        transactionSubTypeService.markInternalTransferDeposit(24841L);

        verify(jdbcTemplate).update(contains("transaction_type_enum = ?"), eq(CredXSavingsTransactionSubType.INTERNAL_TRANSFER.getValue()),
                eq(24841L), eq(1));
        verify(jdbcTemplate, never()).update(anyString(), any(), any(), eq(2));
    }

    @Test
    void skipsTheSubtypeUpdateWhenTheTransactionIdIsMissing() {
        transactionSubTypeService.markInternalTransferWithdrawal(null);

        verify(jdbcTemplate, never()).update(anyString(), any(), any(), any());
    }

    @Test
    void retrieveSubTypesReturnsInternalTransferForValueFive() throws Exception {
        when(jdbcTemplate.query(contains("transaction_sub_type"), any(ResultSetExtractor.class), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    final ResultSetExtractor<?> extractor = invocation.getArgument(1);
                    final ResultSet rs = mock(ResultSet.class);
                    when(rs.next()).thenReturn(true, false);
                    when(rs.getLong("id")).thenReturn(22651L);
                    when(rs.findColumn("transaction_sub_type")).thenReturn(2);
                    when(rs.getInt(2)).thenReturn(5);
                    when(rs.wasNull()).thenReturn(false);
                    return extractor.extractData(rs);
                });

        final Map<Long, CredXSavingsTransactionSubTypeData> subTypes = transactionSubTypeService.retrieveSubTypes(15085L);

        assertEquals(CredXSavingsTransactionSubType.INTERNAL_TRANSFER.getCode(), subTypes.get(22651L).getCode());
        assertEquals(Integer.valueOf(5), subTypes.get(22651L).getValue());
        assertEquals("Internal Transfer", subTypes.get(22651L).getDisplayName());
    }
}
