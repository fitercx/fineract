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
package com.crediblex.fineract.portfolio.starter;

import com.crediblex.fineract.commands.CredXSynchronousCommandProcessingService;
import com.crediblex.fineract.commands.LineOfCreditStatusWebhookPublisher;
import com.crediblex.fineract.commands.LoanStatusWebhookPublisher;
import com.crediblex.fineract.portfolio.account.jobs.executestandinginstructions.CustomExecuteStandingInstructionsTasklet;
import com.crediblex.fineract.portfolio.account.repository.EzySqlLoanLocRepository;
import com.crediblex.fineract.portfolio.account.repository.LoanLpiOutstandingReader;
import com.crediblex.fineract.portfolio.account.service.StandingInstructionLpiSkipNotifier;
import com.crediblex.fineract.portfolio.savings.collection.SharedCollectionLedger;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.database.DatabaseSpecificSQLGenerator;
import org.apache.fineract.portfolio.account.jobs.executestandinginstructions.ExecuteStandingInstructionsTasklet;
import org.apache.fineract.portfolio.account.service.AccountTransfersWritePlatformService;
import org.apache.fineract.portfolio.account.service.StandingInstructionReadPlatformService;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class CrediblexStandingInstructionsOverrideConfiguration {

    @Autowired
    private SavingsAccountAssembler savingsAccountAssembler;

    @Autowired
    public CredXSynchronousCommandProcessingService customCommandProcessingService;

    @Autowired
    private FromJsonHelper fromApiJsonHelper;

    @Bean
    @Primary
    public ExecuteStandingInstructionsTasklet executeStandingInstructionsTasklet(
            StandingInstructionReadPlatformService standingInstructionReadPlatformService, JdbcTemplate jdbcTemplate,
            DatabaseSpecificSQLGenerator sqlGenerator, AccountTransfersWritePlatformService accountTransfersWritePlatformService,
            PlatformTransactionManager transactionManager, LoanStatusWebhookPublisher loanStatusWebhookPublisher,
            TransactionTemplate transactionTemplate, EzySqlLoanLocRepository loanLocLookupRepository,
            LineOfCreditStatusWebhookPublisher lineOfCreditStatusWebhookPublisher, LoanLpiOutstandingReader loanLpiOutstandingReader,
            ObjectProvider<StandingInstructionLpiSkipNotifier> lpiSkipNotifierProvider, SharedCollectionLedger sharedCollectionLedger) {

        return new CustomExecuteStandingInstructionsTasklet(standingInstructionReadPlatformService, jdbcTemplate, sqlGenerator,
                accountTransfersWritePlatformService, savingsAccountAssembler, transactionManager, customCommandProcessingService,
                fromApiJsonHelper, loanStatusWebhookPublisher, transactionTemplate, loanLocLookupRepository,
                lineOfCreditStatusWebhookPublisher, loanLpiOutstandingReader, lpiSkipNotifierProvider, sharedCollectionLedger);
    }
}
