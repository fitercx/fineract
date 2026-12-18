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
package com.crediblex.fineract.portfolio.account.service;

import static org.apache.fineract.portfolio.account.AccountDetailConstants.fromAccountIdParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.fromAccountTypeParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.toAccountIdParamName;
import static org.apache.fineract.portfolio.account.AccountDetailConstants.toAccountTypeParamName;
import static org.apache.fineract.portfolio.account.api.AccountTransfersApiConstants.transferAmountParamName;
import static org.apache.fineract.portfolio.account.api.AccountTransfersApiConstants.transferDateParamName;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.portfolio.loanaccount.service.CredXLoanChargeWritePlatformService;
import com.crediblex.fineract.portfolio.savings.service.CredXSavingsAssociatedLoanService;
import com.crediblex.fineract.portfolio.savings.service.CredXSavingsTransactionSubTypeService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.account.data.AccountTransfersDataValidator;
import org.apache.fineract.portfolio.account.domain.AccountTransferAssembler;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetailRepository;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetails;
import org.apache.fineract.portfolio.account.domain.AccountTransferRepository;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountDomainService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanDownPaymentHandlerService;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.service.LoanUtilService;
import org.apache.fineract.portfolio.savings.domain.GSIMRepositoy;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CustomAccountTransfersWritePlatformServiceImplTest {

    private static final Long FROM_SAVINGS_ID = 15085L;
    private static final Long TO_SAVINGS_ID = 15086L;
    private static final Long WITHDRAWAL_ID = 22651L;
    private static final Long DEPOSIT_ID = 22652L;

    @Mock
    private AccountTransfersDataValidator accountTransfersDataValidator;
    @Mock
    private AccountTransferAssembler accountTransferAssembler;
    @Mock
    private AccountTransferRepository accountTransferRepository;
    @Mock
    private SavingsAccountAssembler savingsAccountAssembler;
    @Mock
    private SavingsAccountDomainService savingsAccountDomainService;
    @Mock
    private LoanAssembler loanAccountAssembler;
    @Mock
    private LoanAccountDomainService loanAccountDomainService;
    @Mock
    private SavingsAccountWritePlatformService savingsAccountWritePlatformService;
    @Mock
    private AccountTransferDetailRepository accountTransferDetailRepository;
    @Mock
    private LoanReadPlatformService loanReadPlatformService;
    @Mock
    private GSIMRepositoy gsimRepository;
    @Mock
    private ConfigurationDomainService configurationDomainService;
    @Mock
    private ExternalIdFactory externalIdFactory;
    @Mock
    private FineractProperties fineractProperties;
    @Mock
    private LoanDownPaymentHandlerService loanDownPaymentHandlerService;
    @Mock
    private LoanUtilService loanUtilService;
    @Mock
    private LoanLifecycleStateMachine defaultLoanLifecycleStateMachine;
    @Mock
    private BusinessEventNotifierService businessEventNotifierService;
    @Mock
    private CredXSavingsTransactionSubTypeService transactionSubTypeService;
    @Mock
    private CredXSavingsAssociatedLoanService associatedLoanService;
    @Mock
    private CredXLoanChargeWritePlatformService credXLoanChargeWritePlatformService;

    @InjectMocks
    private CustomAccountTransfersWritePlatformServiceImpl accountTransfersWritePlatformService;

    private JsonCommand command;
    private SavingsAccount fromSavingsAccount;
    private SavingsAccount toSavingsAccount;
    private SavingsAccountTransaction withdrawal;
    private SavingsAccountTransaction deposit;

    @BeforeEach
    void setUp() {
        command = org.mockito.Mockito.mock(JsonCommand.class);
        when(command.localDateValueOfParameterNamed(transferDateParamName)).thenReturn(LocalDate.of(2026, 12, 17));
        when(command.bigDecimalValueOfParameterNamed(transferAmountParamName)).thenReturn(new BigDecimal("100.00"));
        when(command.extractLocale()).thenReturn(Locale.ENGLISH);
        when(command.dateFormat()).thenReturn("dd MMMM yyyy");
        when(command.integerValueSansLocaleOfParameterNamed(fromAccountTypeParamName)).thenReturn(2);
        when(command.longValueOfParameterNamed(fromAccountIdParamName)).thenReturn(FROM_SAVINGS_ID);
        when(command.longValueOfParameterNamed(toAccountIdParamName)).thenReturn(TO_SAVINGS_ID);

        fromSavingsAccount = savingsAccount(client(10414L));
        when(fromSavingsAccount.isWithdrawalFeeApplicableForTransfer()).thenReturn(false);
        when(savingsAccountAssembler.assembleFrom(FROM_SAVINGS_ID, false)).thenReturn(fromSavingsAccount);

        withdrawal = org.mockito.Mockito.mock(SavingsAccountTransaction.class);
        lenient().when(withdrawal.getId()).thenReturn(WITHDRAWAL_ID);
        when(savingsAccountDomainService.handleWithdrawal(any(), any(), any(), any(), isNull(), any(), eq(false))).thenReturn(withdrawal);
    }

    @Test
    void sameClientSavingsTransferMarksBothSidesAsInternalTransfer() {
        stubDestinationSavings(client(10414L));
        final AccountTransferDetails details = org.mockito.Mockito.mock(AccountTransferDetails.class);
        when(details.getId()).thenReturn(17480L);
        when(accountTransferAssembler.assembleSavingsToSavingsTransfer(eq(command), eq(fromSavingsAccount), eq(toSavingsAccount),
                eq(withdrawal), eq(deposit))).thenReturn(details);

        accountTransfersWritePlatformService.create(command);

        verify(transactionSubTypeService).markInternalTransferWithdrawal(WITHDRAWAL_ID);
        verify(transactionSubTypeService).markInternalTransferDeposit(DEPOSIT_ID);
        verify(transactionSubTypeService, never()).markEmiTransfer(any());
    }

    @Test
    void differentClientSavingsTransferIsNotAnInternalTransfer() {
        stubDestinationSavings(client(10413L));
        final AccountTransferDetails details = org.mockito.Mockito.mock(AccountTransferDetails.class);
        when(details.getId()).thenReturn(17481L);
        when(accountTransferAssembler.assembleSavingsToSavingsTransfer(eq(command), eq(fromSavingsAccount), eq(toSavingsAccount),
                eq(withdrawal), eq(deposit))).thenReturn(details);

        accountTransfersWritePlatformService.create(command);

        verify(transactionSubTypeService, never()).markInternalTransferWithdrawal(any());
        verify(transactionSubTypeService, never()).markInternalTransferDeposit(any());
        verify(transactionSubTypeService, never()).markEmiTransfer(any());
    }

    @Test
    void nullClientSavingsTransferIsNotAnInternalTransfer() {
        stubDestinationSavings(client(10414L));
        when(fromSavingsAccount.getClient()).thenReturn(null);
        final AccountTransferDetails details = org.mockito.Mockito.mock(AccountTransferDetails.class);
        when(details.getId()).thenReturn(17482L);
        when(accountTransferAssembler.assembleSavingsToSavingsTransfer(eq(command), eq(fromSavingsAccount), eq(toSavingsAccount),
                eq(withdrawal), eq(deposit))).thenReturn(details);

        accountTransfersWritePlatformService.create(command);

        verify(transactionSubTypeService, never()).markInternalTransferWithdrawal(any());
        verify(transactionSubTypeService, never()).markInternalTransferDeposit(any());
    }

    @Test
    void savingsToLoanTransferMarksOnlyTheWithdrawalAsEmiTransfer() {
        when(command.integerValueSansLocaleOfParameterNamed(toAccountTypeParamName)).thenReturn(1);
        when(loanAccountAssembler.assembleFrom(TO_SAVINGS_ID)).thenThrow(new IllegalStateException("stop after the subtype stamp"));

        assertThrows(IllegalStateException.class, () -> accountTransfersWritePlatformService.create(command));

        verify(transactionSubTypeService).markEmiTransfer(WITHDRAWAL_ID);
        verify(transactionSubTypeService, never()).markInternalTransferWithdrawal(any());
        verify(transactionSubTypeService, never()).markInternalTransferDeposit(any());
    }

    private void stubDestinationSavings(final Client destinationClient) {
        when(command.integerValueSansLocaleOfParameterNamed(toAccountTypeParamName)).thenReturn(2);
        toSavingsAccount = savingsAccount(destinationClient);
        when(savingsAccountAssembler.assembleFrom(TO_SAVINGS_ID, false)).thenReturn(toSavingsAccount);
        deposit = org.mockito.Mockito.mock(SavingsAccountTransaction.class);
        lenient().when(deposit.getId()).thenReturn(DEPOSIT_ID);
        when(savingsAccountDomainService.handleDeposit(any(), any(), any(), any(), isNull(), eq(true), eq(true), eq(false)))
                .thenReturn(deposit);
    }

    private static Client client(final Long id) {
        final Client client = org.mockito.Mockito.mock(Client.class);
        lenient().when(client.getId()).thenReturn(id);
        return client;
    }

    private static SavingsAccount savingsAccount(final Client client) {
        final SavingsAccount account = org.mockito.Mockito.mock(SavingsAccount.class);
        final MonetaryCurrency currency = org.mockito.Mockito.mock(MonetaryCurrency.class);
        lenient().when(currency.getCode()).thenReturn("AED");
        lenient().when(account.getCurrency()).thenReturn(currency);
        lenient().when(account.getClient()).thenReturn(client);
        return account;
    }
}
