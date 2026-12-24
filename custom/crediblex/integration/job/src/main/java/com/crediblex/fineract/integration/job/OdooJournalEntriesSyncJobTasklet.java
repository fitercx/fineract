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

import com.crediblex.fineract.accounting.journalentry.service.LOCAccountingHelper;
import com.crediblex.fineract.integration.odoo.domain.FailedEntryDetail;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSync;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSyncRepository;
import com.crediblex.fineract.integration.odoo.service.EntryProcessingResult;
import com.crediblex.fineract.integration.odoo.service.JournalEntryOdooTrackingService;
import com.crediblex.fineract.integration.odoo.service.OdooJournalEntryService;
import com.crediblex.fineract.integration.odoo.service.SlackNotificationService;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAudit;
import com.crediblex.fineract.portfolio.loanaccount.domain.LoanMonthlyAccrualJobAuditRepository;
import com.crediblex.fineract.portfolio.loanaccount.service.BackdatedClosureAccrualAlertService;
import com.crediblex.fineract.portfolio.loanaccount.service.BackdatedClosureAccrualAlertService.PendingAlert;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Tasklet for synchronizing journal entries from Fineract to Odoo ERP system
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OdooJournalEntriesSyncJobTasklet implements Tasklet {

    private final JournalEntryOdooSyncRepository journalEntryOdooSyncRepository;
    private final JournalEntryOdooTrackingService journalEntryOdooTrackingService;
    private final OdooJournalEntryService odooJournalEntryService;
    private final LoanMonthlyAccrualJobAuditRepository loanMonthlyAccrualJobAuditRepository;
    private final GLAccountRepository glAccountRepository;
    private final JdbcTemplate jdbcTemplate;
    private final LOCAccountingHelper locAccountingHelper;
    private final BackdatedClosureAccrualAlertService backdatedClosureAccrualAlertService;

    // Optional: Slack notification service (only available if slack.enabled=true)
    private SlackNotificationService slackNotificationService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSlackNotificationService(SlackNotificationService slackNotificationService) {
        this.slackNotificationService = slackNotificationService;
    }

    // Product Short Names
    private static final String RBF_PRODUCT_SHORT_NAME = "RBF";
    private static final String PF_PRODUCT_SHORT_NAME = "PF";
    private static final String RF_PRODUCT_SHORT_NAME = "RF";

    // GL Account codes for RBF accrual journal entries (default)
    private static final String RBF_INTEREST_INCOME_GL_CODE = "300000";
    private static final String RBF_INTEREST_RECEIVABLE_GL_CODE = "100034";

    // GL Account codes for LPLL (LOC Payable) accrual journal entries
    private static final String PF_INTEREST_INCOME_GL_CODE = "300009";
    private static final String PF_INTEREST_RECEIVABLE_GL_CODE = "100036";

    // GL Account codes for LRL / ID (Receivables Facility) accrual journal entries
    // Finance: debit Deferred Interest Income (200084), not Interest Receivable (100035)
    private static final String RF_INTEREST_INCOME_GL_CODE = "300008";
    private static final String RF_DEFERRED_INTEREST_INCOME_GL_CODE = "200084";

    private static final String CASH_MARGIN_EVENT = "SAVINGS_DEPOSIT_TO_CASH_MARGIN";
    private static final String ODOO_ACCRUAL_JOURNAL_CODE = "ACCR";
    private static final String ODOO_EARLY_CLOSURE_JOURNAL_CODE = "BNK8";
    private static final int MAX_CLOSURE_REVERSAL_ALERTS_PER_RUN = 40;

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws Exception {
        log.info("Starting Odoo Journal Entries Sync Job execution...");

        try {
            // Step 0: Tell finance about summed accruals that a backdated closure reversed
            sendClosureAccrualReversalAlerts();

            // Step 1: Process unposted loan accrual summations and create journal entries
            processLoanAccrualJournalEntries();

            // Step 2: Get all pending journal entries that need to be synced to Odoo
            List<JournalEntryOdooSync> pendingEntries = excludeNonRecourseLocEntries(journalEntryOdooSyncRepository.findPendingEntries());
            log.info("Found {} pending journal entries to sync to Odoo", pendingEntries.size());

            // Group entries by loan ID (entries without loan ID will be processed individually)
            Map<Long, List<JournalEntryOdooSync>> entriesByLoanId = pendingEntries.stream().filter(entry -> entry.getLoanId() != null)
                    .collect(Collectors.groupingBy(JournalEntryOdooSync::getLoanId));

            // Get entries without loan ID (savings transactions, manual entries, etc.)
            List<JournalEntryOdooSync> entriesWithoutLoanId = pendingEntries.stream().filter(entry -> entry.getLoanId() == null)
                    .collect(Collectors.toList());

            int successCount = 0;
            int failureCount = 0;
            int movesCreated = 0;

            // List to collect failed entry details for Slack notification
            List<FailedEntryDetail> failedEntryDetails = new ArrayList<>();

            // Process entries grouped by loan ID
            for (Map.Entry<Long, List<JournalEntryOdooSync>> loanGroup : entriesByLoanId.entrySet()) {
                Long loanId = loanGroup.getKey();
                List<JournalEntryOdooSync> loanEntries = loanGroup.getValue();

                log.info("Processing {} journal entries for loan ID: {}", loanEntries.size(), loanId);

                try {
                    // Validate GL accounts exist in Odoo before posting
                    Map<String, Boolean> validationResults = validateGLAccountsExistInOdooWithDetails(loanEntries);
                    List<String> invalidAccounts = validationResults.entrySet().stream().filter(entry -> !entry.getValue())
                            .map(Map.Entry::getKey).collect(Collectors.toList());

                    if (!invalidAccounts.isEmpty()) {
                        String errorMsg = String.format("GL accounts do not exist in Odoo for loan %d: %s", loanId,
                                String.join(", ", invalidAccounts));
                        log.error("GL account validation failed for loan {} - Missing accounts: {}", loanId, invalidAccounts);
                        for (JournalEntryOdooSync sync : loanEntries) {
                            journalEntryOdooTrackingService.markAsFailed(sync.getJournalEntry().getId(), errorMsg);
                            failureCount++;

                            // Collect failed entry details for Slack notification
                            failedEntryDetails.add(createFailedEntryDetail(sync, errorMsg));
                        }
                        continue;
                    }

                    // Post all journal entries for this loan (may create multiple moves for different journals)
                    EntryProcessingResult result = processJournalEntriesForLoan(loanId, loanEntries);

                    successCount += result.getSuccessCount();
                    failureCount += result.getFailureCount();
                    movesCreated += result.getMovesCreated();

                    // Collect failed entry details from result for Slack notification
                    if (result.hasAnyFailure()) {
                        // Build a map for O(1) lookup instead of O(n) stream filter for each failed entry
                        Map<Long, JournalEntryOdooSync> entryById = loanEntries.stream()
                                .collect(Collectors.toMap(sync -> sync.getJournalEntry().getId(), sync -> sync));

                        for (Map.Entry<Long, String> failedEntry : result.getFailedEntryIds().entrySet()) {
                            Long failedEntryId = failedEntry.getKey();
                            String errorMsg = failedEntry.getValue();

                            JournalEntryOdooSync sync = entryById.get(failedEntryId);
                            if (sync != null) {
                                failedEntryDetails.add(createFailedEntryDetail(sync, errorMsg));
                            }
                        }
                    }

                    if (result.getSuccessCount() > 0) {
                        log.info("Successfully posted {} out of {} journal entries for loan {} to Odoo across {} moves",
                                result.getSuccessCount(), loanEntries.size(), loanId, result.getMovesCreated());
                    }
                    if (result.getFailureCount() > 0) {
                        log.warn("Failed to post {} out of {} journal entries for loan {}", result.getFailureCount(), loanEntries.size(),
                                loanId);
                    }

                } catch (Exception e) {
                    // If enhanced processing fails completely, fall back to original behavior
                    // Mark all entries as failed with the same error message (original behavior)
                    String specificError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    String detailedErrorMsg;

                    // Handle specific constraint violations (keeping original logic)
                    if (specificError.contains("account_move_line_account_id_fkey")) {
                        String accountDetails = loanEntries.stream()
                                .map(sync -> String.format("JE %d: GL Code '%s' (Account: %s)", sync.getJournalEntry().getId(),
                                        sync.getJournalEntry().getGlAccount().getGlCode(), sync.getJournalEntry().getGlAccount().getName()))
                                .collect(Collectors.joining("; "));

                        detailedErrorMsg = String.format(
                                "GL Account foreign key constraint violation for loan %d. Accounts in entries: %s. One or more mapped account IDs do not exist in Odoo.",
                                loanId, accountDetails);
                        log.error("GL Account constraint violation for loan {} - Account details: {}", loanId, accountDetails);
                        log.error("This suggests account mapping returned invalid account IDs or accounts were deleted/archived in Odoo");
                    } else if (specificError.contains("constraint") || specificError.contains("fkey")) {
                        detailedErrorMsg = String.format("Database constraint violation for loan %d: %s. Check data integrity.", loanId,
                                specificError);
                        log.error("Database constraint violation for loan {}: {}", loanId, specificError);
                    } else {
                        detailedErrorMsg = String.format("Failed to post journal entries for loan %d to Odoo: %s", loanId, specificError);
                        log.error("Failed to post journal entries for loan {} to Odoo - Error: {}", loanId, specificError, e);
                    }

                    // Mark all entries as failed (original behavior)
                    for (JournalEntryOdooSync sync : loanEntries) {
                        journalEntryOdooTrackingService.markAsFailed(sync.getJournalEntry().getId(), detailedErrorMsg);
                        failureCount++;

                        // Collect failed entry details for Slack notification
                        failedEntryDetails.add(createFailedEntryDetail(sync, detailedErrorMsg));
                    }
                }
            }

            // Entries without loan ID: SAVINGS_DEPOSIT_TO_CASH_MARGIN entries are posted as one group, Fallback
            // savings (FBSA) entries as one group per savings transaction. Any other entry without a loan stays
            // pending.
            List<JournalEntryOdooSync> cashMarginEntries = entriesWithoutLoanId.stream()
                    .filter(entry -> CASH_MARGIN_EVENT.equals(entry.getBusinessEventType())).collect(Collectors.toList());

            List<List<JournalEntryOdooSync>> noLoanGroups = new ArrayList<>();
            if (!cashMarginEntries.isEmpty()) {
                noLoanGroups.add(cashMarginEntries);
            }
            noLoanGroups.addAll(groupFallbackSavingsEntriesByTransaction(entriesWithoutLoanId));

            for (List<JournalEntryOdooSync> group : noLoanGroups) {
                EntryProcessingResult result = processNoLoanGroup(group.get(0).getBusinessEventType(), group, failedEntryDetails);
                successCount += result.getSuccessCount();
                failureCount += result.getFailureCount();
                movesCreated += result.getMovesCreated();
            }

            // Every shared account entry should have a loan or an unallocated event. Anything else would wait forever.
            for (JournalEntryOdooSync entry : entriesWithoutLoanId) {
                if (!CASH_MARGIN_EVENT.equals(entry.getBusinessEventType())
                        && !JournalEntryOdooTrackingService.isNoLoanSavingsEvent(entry.getBusinessEventType())
                        && journalEntryOdooTrackingService.isOnSharedCollectionAccount(entry.getJournalEntry())) {
                    failureCount++;
                    failedEntryDetails.add(createFailedEntryDetail(entry, "Shared collection account entry has no loan and stays pending"));
                }
            }

            log.info("Odoo Journal Entries Sync Job completed - Success: {}, Failures: {}, Moves Created: {}", successCount, failureCount,
                    movesCreated);

            // Send Slack notification if there are failures
            if (failureCount > 0 && slackNotificationService != null) {
                slackNotificationService.sendOdooSyncFailureNotification(failureCount, successCount, failedEntryDetails);
            }

        } catch (Exception e) {
            log.error("Error during Odoo Journal Entries Sync Job execution", e);
            throw e;
        }

        log.info("Completed Odoo Journal Entries Sync Job execution");
        return RepeatStatus.FINISHED;
    }

    /**
     * Fallback savings (FBSA) entries grouped per savings transaction, so each Fineract transaction becomes its own
     * balanced Odoo move. Rows tagged before the FBSA events existed (SAVINGS_DEPOSIT / SAVINGS_WITHDRAWAL) are not
     * selected; finance posted those manually.
     */
    static List<List<JournalEntryOdooSync>> groupFallbackSavingsEntriesByTransaction(List<JournalEntryOdooSync> entriesWithoutLoanId) {
        Map<Long, List<JournalEntryOdooSync>> byTransaction = new LinkedHashMap<>();
        for (JournalEntryOdooSync entry : entriesWithoutLoanId) {
            if (!JournalEntryOdooTrackingService.isNoLoanSavingsEvent(entry.getBusinessEventType())
                    || entry.getJournalEntry().getSavingsTransactionId() == null) {
                continue;
            }
            byTransaction.computeIfAbsent(entry.getJournalEntry().getSavingsTransactionId(), k -> new ArrayList<>()).add(entry);
        }
        return new ArrayList<>(byTransaction.values());
    }

    /**
     * Posts a group of journal entries that have no loan ID as one business event and collects failures for the Slack
     * notification.
     */
    private EntryProcessingResult processNoLoanGroup(String businessEventType, List<JournalEntryOdooSync> entries,
            List<FailedEntryDetail> failedEntryDetails) {
        log.info("Processing {} journal entries for business event type: {}", entries.size(), businessEventType);

        try {
            EntryProcessingResult result = processJournalEntriesForBusinessEvent(businessEventType, entries);

            if (result.hasAnyFailure()) {
                Map<Long, JournalEntryOdooSync> entryById = entries.stream()
                        .collect(Collectors.toMap(sync -> sync.getJournalEntry().getId(), sync -> sync));
                for (Map.Entry<Long, String> failedEntry : result.getFailedEntryIds().entrySet()) {
                    JournalEntryOdooSync sync = entryById.get(failedEntry.getKey());
                    if (sync != null) {
                        failedEntryDetails.add(createFailedEntryDetail(sync, failedEntry.getValue()));
                    }
                }
            }

            if (result.getSuccessCount() > 0) {
                log.info("Successfully posted {} out of {} journal entries for business event {} to Odoo across {} moves",
                        result.getSuccessCount(), entries.size(), businessEventType, result.getMovesCreated());
            }
            if (result.getFailureCount() > 0) {
                log.warn("Failed to post {} out of {} journal entries for business event {}", result.getFailureCount(), entries.size(),
                        businessEventType);
            }
            return result;

        } catch (Exception e) {
            String specificError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            String detailedErrorMsg = String.format("Failed to post journal entries for business event %s to Odoo: %s", businessEventType,
                    specificError);
            log.error("Failed to post journal entries for business event {} to Odoo - Error: {}", businessEventType, specificError, e);

            Map<Long, String> failedEntryIds = new HashMap<>();
            for (JournalEntryOdooSync sync : entries) {
                journalEntryOdooTrackingService.markAsFailed(sync.getJournalEntry().getId(), detailedErrorMsg);
                failedEntryIds.put(sync.getJournalEntry().getId(), detailedErrorMsg);
                failedEntryDetails.add(createFailedEntryDetail(sync, detailedErrorMsg));
            }
            return new EntryProcessingResult(List.of(), failedEntryIds, 0, Map.of());
        }
    }

    /**
     * Receivable Non-Recourse LOC entries are not posted to Odoo yet. Tracking records are not created for them, this
     * guards against rows created before that rule existed. They are left pending (not marked posted or failed). A loan
     * whose LOC type cannot be checked is skipped too and retried on the next run.
     */
    private List<JournalEntryOdooSync> excludeNonRecourseLocEntries(List<JournalEntryOdooSync> pendingEntries) {
        Map<Long, Boolean> excludeByLoanId = new HashMap<>();
        List<JournalEntryOdooSync> filtered = pendingEntries.stream().filter(
                entry -> entry.getLoanId() == null || !excludeByLoanId.computeIfAbsent(entry.getLoanId(), this::isNonRecourseOrUnknown))
                .toList();
        if (filtered.size() != pendingEntries.size()) {
            log.info("Skipped {} pending journal entries belonging to Receivable Non-Recourse LOC loans",
                    pendingEntries.size() - filtered.size());
        }
        return filtered;
    }

    private boolean isNonRecourseOrUnknown(Long loanId) {
        try {
            return locAccountingHelper.isNonRecourseLocLoan(loanId);
        } catch (Exception e) {
            log.warn("Could not check LOC type for loan {}; leaving its journal entries pending", loanId, e);
            return true;
        }
    }

    /**
     * Rows stay unsent when Slack is disabled or fails, so they go out on a later run. Capped per run to stay within
     * Slack's 50-block message limit.
     */
    private void sendClosureAccrualReversalAlerts() {
        if (slackNotificationService == null) {
            return;
        }
        try {
            final List<PendingAlert> pending = backdatedClosureAccrualAlertService.findPending(MAX_CLOSURE_REVERSAL_ALERTS_PER_RUN);
            if (pending.isEmpty()) {
                return;
            }
            if (slackNotificationService.sendClosureAccrualReversalNotification(pending.stream().map(PendingAlert::toSlackLine).toList())) {
                backdatedClosureAccrualAlertService.markAlerted(pending.stream().map(PendingAlert::id).toList());
                log.info("Alerted finance about {} accrual(s) reversed by backdated closures", pending.size());
            }
        } catch (Exception e) {
            log.error("Closure accrual reversal alert failed; it will be retried on the next run", e);
        }
    }

    /**
     * Process unposted loan monthly accrual summations by creating corresponding journal entries. This method creates
     * debit and credit entries for interest accruals and marks them for Odoo posting.
     */
    private void processLoanAccrualJournalEntries() {
        try {
            // Find all loan accrual records that haven't been posted to Odoo yet
            List<LoanMonthlyAccrualJobAudit> unpostedAccruals = loanMonthlyAccrualJobAuditRepository.findUnpostedAccruals();
            log.info("Found {} unposted loan accrual summations to process", unpostedAccruals.size());

            if (unpostedAccruals.isEmpty()) {
                return;
            }

            int successCount = 0;
            int failureCount = 0;

            for (LoanMonthlyAccrualJobAudit accrualAudit : unpostedAccruals) {
                try {
                    // Get the loan product short name to determine GL codes
                    String productShortName = getLoanProductShortName(accrualAudit.getLoanId());

                    // Get GL codes based on product type
                    String interestIncomeGlCode = getInterestIncomeGlCodeForProduct(productShortName);
                    String accrualDebitGlCode = getAccrualDebitGlCodeForProduct(productShortName);

                    log.info("Processing accrual for Loan ID: {}, Product: {}, using GL codes: Income(CR)={}, Debit={}",
                            accrualAudit.getLoanId(), productShortName, interestIncomeGlCode, accrualDebitGlCode);

                    // Validate GL accounts exist before posting
                    glAccountRepository.findOneByGlCode(interestIncomeGlCode).orElseThrow(
                            () -> new RuntimeException("Interest Income GL Account with code " + interestIncomeGlCode + " not found"));

                    glAccountRepository.findOneByGlCode(accrualDebitGlCode).orElseThrow(
                            () -> new RuntimeException("Accrual debit GL Account with code " + accrualDebitGlCode + " not found"));

                    createAccrualJournalEntries(accrualAudit, interestIncomeGlCode, accrualDebitGlCode);

                    // Mark as posted to Odoo
                    accrualAudit.setPostedToOdoo(true);
                    loanMonthlyAccrualJobAuditRepository.saveAndFlush(accrualAudit);

                    successCount++;
                    log.info("Successfully created accrual journal entries for Loan ID: {} with amount: {}", accrualAudit.getLoanId(),
                            accrualAudit.getTotalInterestAccrualDerived());

                } catch (Exception e) {
                    failureCount++;
                    log.error("Failed to create accrual journal entries for Loan ID: {}", accrualAudit.getLoanId(), e);
                }
            }

            log.info("Loan accrual journal entries processing completed - Success: {}, Failures: {}", successCount, failureCount);

        } catch (Exception e) {
            log.error("Error during loan accrual journal entries processing", e);
            throw new RuntimeException("Failed to process loan accrual journal entries", e);
        }
    }

    /**
     * Get the Interest Income GL code based on the loan product short name.
     *
     * @param productShortName
     *            The loan product short name
     * @return The appropriate Interest Income GL code
     */
    private String getInterestIncomeGlCodeForProduct(String productShortName) {
        if (productShortName == null) {
            log.warn("Product short name is null, using default RBF GL code");
            return RBF_INTEREST_INCOME_GL_CODE;
        }

        return switch (productShortName) {
            case PF_PRODUCT_SHORT_NAME -> PF_INTEREST_INCOME_GL_CODE;
            case RF_PRODUCT_SHORT_NAME -> RF_INTEREST_INCOME_GL_CODE;
            case RBF_PRODUCT_SHORT_NAME -> RBF_INTEREST_INCOME_GL_CODE;
            default -> {
                log.debug("Unknown product short name '{}', using default RBF GL code", productShortName);
                yield RBF_INTEREST_INCOME_GL_CODE;
            }
        };
    }

    /**
     * Get the debit-side accrual GL code based on the loan product short name.
     * <ul>
     * <li>RBF / PF → Interest Receivable</li>
     * <li>RF (ID) → Deferred Interest Income (200084)</li>
     * </ul>
     *
     * @param productShortName
     *            The loan product short name
     * @return The appropriate debit GL code for the accrual entry
     */
    private String getAccrualDebitGlCodeForProduct(String productShortName) {
        if (productShortName == null) {
            log.warn("Product short name is null, using default RBF GL code");
            return RBF_INTEREST_RECEIVABLE_GL_CODE;
        }

        return switch (productShortName) {
            case PF_PRODUCT_SHORT_NAME -> PF_INTEREST_RECEIVABLE_GL_CODE;
            case RF_PRODUCT_SHORT_NAME -> RF_DEFERRED_INTEREST_INCOME_GL_CODE;
            case RBF_PRODUCT_SHORT_NAME -> RBF_INTEREST_RECEIVABLE_GL_CODE;
            default -> {
                log.debug("Unknown product short name '{}', using default RBF GL code", productShortName);
                yield RBF_INTEREST_RECEIVABLE_GL_CODE;
            }
        };
    }

    /**
     * Get the loan product short name for a given loan ID by querying the database.
     *
     * @param loanId
     *            The loan ID
     * @return The loan product short name, or null if not found
     */
    private String getLoanProductShortName(Long loanId) {
        if (loanId == null) {
            return null;
        }

        try {
            String sql = "SELECT lp.short_name FROM m_loan l " + "JOIN m_product_loan lp ON l.product_id = lp.id " + "WHERE l.id = ?";
            return jdbcTemplate.queryForObject(sql, String.class, loanId);
        } catch (Exception e) {
            log.warn("Failed to get loan product short name for loan ID {}: {}", loanId, e.getMessage());
            return null;
        }
    }

    /**
     * Post accrual journal entries directly to Odoo without creating database records. Creates debit and credit journal
     * lines on-the-fly and posts them to Odoo.
     *
     * @param accrualAudit
     *            The accrual audit record containing loan and amount details
     * @param interestIncomeGlCode
     *            The GL code for interest income (credit account)
     * @param accrualDebitGlCode
     *            The product-specific debit GL code (Interest Receivable for RBF/PF; Deferred Interest Income for
     *            RF/ID)
     */
    private void createAccrualJournalEntries(LoanMonthlyAccrualJobAudit accrualAudit, String interestIncomeGlCode,
            String accrualDebitGlCode) {

        // Finance only knows the loan id. The accrual audit id is an internal row key and must not appear in the Odoo
        // ref.
        String transactionId = ODOO_ACCRUAL_JOURNAL_CODE + "_" + accrualAudit.getLoanId() + "_" + System.currentTimeMillis();
        BigDecimal accrualAmount = accrualAudit.getTotalInterestAccrualDerived();
        LocalDate transactionDate = accrualAudit.getGeneratedOnDate();
        String description = "Interest Accrual - Loan ID: " + accrualAudit.getLoanId();

        try {
            // Post accrual journal entries directly to Odoo without creating database records
            Long odooMoveId = odooJournalEntryService.postAccrualJournalEntriesToOdoo(accrualAudit.getLoanId(), transactionId,
                    transactionDate, description, accrualAmount, interestIncomeGlCode, // Credit (product-specific)
                    accrualDebitGlCode, // Debit (product-specific)
                    ODOO_ACCRUAL_JOURNAL_CODE);

            if (odooMoveId != null) {
                log.info("Successfully posted accrual journal entries to Odoo for Loan ID: {} with move ID: {} and amount: {}",
                        accrualAudit.getLoanId(), odooMoveId, accrualAmount);
            } else {
                throw new RuntimeException("Failed to post accrual journal entries to Odoo - No move ID returned");
            }

        } catch (Exception e) {
            log.error("Failed to post accrual journal entries to Odoo for Loan ID: {} with amount: {}", accrualAudit.getLoanId(),
                    accrualAmount, e);
            throw e;
        }

        log.debug("Posted accrual journal entries to Odoo for Loan ID: {} with transaction ID: {}", accrualAudit.getLoanId(),
                transactionId);
    }

    /**
     * Process early closure journal entries for a specific loan. This method checks if the loan is closed (status 600)
     * and has EARLY_CLOSURE business event type entries.
     *
     * @param loanId
     *            The ID of the loan to process
     * @param loanEntries
     *            The journal entries for this loan
     * @return true if early closure entries were found and processed, false otherwise
     */
    private void processEarlyClosureJournalEntriesForLoan(Long loanId, List<JournalEntryOdooSync> loanEntries) {
        // Check if there are any EARLY_CLOSURE business event type entries
        List<JournalEntryOdooSync> earlyClosureEntries = loanEntries.stream()
                .filter(entry -> "EARLY_CLOSURE".equals(entry.getBusinessEventType())).collect(Collectors.toList());

        if (earlyClosureEntries.isEmpty()) {
            log.debug("No early closure entries found for loan ID: {}", loanId);
            return; // Exit early if no entries to process
        }

        log.info("Found {} early closure journal entries for loan ID: {}", earlyClosureEntries.size(), loanId);

        try {
            // Check loan status to confirm it is closed (status 600)
            // You can add a loan repository call here to verify loan status if needed
            // For now, we'll proceed based on the presence of EARLY_CLOSURE entries

            // Process early closure entries with specific transformation logic

            log.info("Processing {} early closure journal entries for loan ID: {}", earlyClosureEntries.size(), loanId);

            // Placeholder for early closure processing logic
            // This will be implemented in the next step based on your requirements
            processEarlyClosureEntriesGroup(loanId, earlyClosureEntries);

        } catch (Exception e) {
            log.error("Failed to process early closure entries for loan ID: {}", loanId, e);

            // Mark entries as failed
            String errorMsg = "Failed to process early closure entries for loan " + loanId + ": " + e.getMessage();
            for (JournalEntryOdooSync sync : earlyClosureEntries) {
                journalEntryOdooTrackingService.markAsFailed(sync.getJournalEntry().getId(), errorMsg);
            }
        }
    }

    /**
     * Process grouped early closure entries and send them to Odoo. This method transforms the database journal entries
     * into the required Odoo format with remapping and additional entries.
     *
     * @param loanId
     *            The ID of the loan
     * @param earlyClosureEntries
     *            The early closure journal entries to process
     */
    private void processEarlyClosureEntriesGroup(Long loanId, List<JournalEntryOdooSync> earlyClosureEntries) {
        log.info("Processing early closure entries group for loan ID: {} with {} entries", loanId, earlyClosureEntries.size());

        // Validate that we have entries to process
        if (earlyClosureEntries == null || earlyClosureEntries.isEmpty()) {
            log.warn("No early closure entries to process for loan ID: {}", loanId);
            return;
        }

        try {
            // Create the transformed journal lines for Odoo
            List<Map<String, Object>> odooJournalLines = createEarlyClosureOdooJournalLines(loanId, earlyClosureEntries);

            // Get transaction date from the first entry (they should all be from the same transaction)
            LocalDate transactionDate = earlyClosureEntries.get(0).getJournalEntry().getTransactionDate();

            // Post to Odoo using the transformed journal lines and reusing existing service methods
            Long odooMoveId = odooJournalEntryService.postEarlyClosureJournalEntriesToOdoo(loanId, odooJournalLines, transactionDate,
                    ODOO_EARLY_CLOSURE_JOURNAL_CODE);

            if (odooMoveId != null) {
                // Mark all original entries as posted
                for (JournalEntryOdooSync entry : earlyClosureEntries) {
                    journalEntryOdooTrackingService.markAsPosted(entry.getJournalEntry().getId(), odooMoveId);
                }
                log.info("Successfully posted {} early closure journal entries for loan {} to Odoo with move ID: {}",
                        earlyClosureEntries.size(), loanId, odooMoveId);
            } else {
                throw new RuntimeException("Failed to post early closure journal entries to Odoo - No move ID returned");
            }

        } catch (Exception e) {
            log.error("Failed to process early closure entries for loan ID: {}", loanId, e);
            throw e;
        }
    }

    /**
     * Create the transformed journal lines for early closure entries to be sent to Odoo. This method handles the
     * mapping and creation of additional entries as per requirements.
     *
     * @param loanId
     *            The ID of the loan
     * @param earlyClosureEntries
     *            The original journal entries from the database
     * @return List of transformed journal lines for Odoo
     */
    private List<Map<String, Object>> createEarlyClosureOdooJournalLines(Long loanId, List<JournalEntryOdooSync> earlyClosureEntries) {
        List<Map<String, Object>> odooJournalLines = new ArrayList<>();
        BigDecimal feeAmount = BigDecimal.ZERO;

        // Process each original journal entry and transform/map as needed
        for (JournalEntryOdooSync entrySync : earlyClosureEntries) {
            var journalEntry = entrySync.getJournalEntry();
            if (journalEntry.getGlAccount() == null) {
                log.warn("Skipping journal entry with null GL account for loan ID: {}", loanId);
                continue;
            }

            String glCode = journalEntry.getGlAccount().getGlCode();
            String accountName = journalEntry.getGlAccount().getName();
            BigDecimal amount = journalEntry.getAmount();
            boolean isDebit = journalEntry.isDebitEntry();

            // Transform entries based on account names and business rules
            switch (glCode) {
                case "Fees Receivable": // Maps to Early Settlement Fee Revenue (300002)
                    feeAmount = amount; // Store fee amount for additional entries
                    odooJournalLines
                            .add(createOdooJournalLine("Early Settlement Fee Revenue", "Revenue", isDebit ? "DR" : "CR", amount, "300002"));
                break;

                case "Liability Transfer": // Maps to Working Capital Loan (210003)
                    odooJournalLines.add(
                            createOdooJournalLine("Working Capital Loan", "Working Capital Loan", isDebit ? "DR" : "CR", amount, "210003"));
                break;

                default:
                    // For all other GL codes, use the original journal entry data
                    String accountType = journalEntry.getGlAccount().getDescription() != null ? journalEntry.getGlAccount().getDescription()
                            : "Other";

                    odooJournalLines.add(createOdooJournalLine(accountName, accountType, isDebit ? "DR" : "CR", amount, glCode));
                break;
            }
        }

        // Add the two additional entries for Early Settlement Fee - Receivable (if fee amount > 0)
        if (feeAmount.compareTo(BigDecimal.ZERO) > 0) {
            // Early Settlement Fee - Receivable DR entry
            odooJournalLines.add(createOdooJournalLine("Early Settlement Fee - Receivable", "Current Asset", "DR", feeAmount, "100065"));

            // Early Settlement Fee - Receivable CR entry (balancing entry)
            odooJournalLines.add(createOdooJournalLine("Early Settlement Fee - Receivable", "Current Asset", "CR", feeAmount, "100065"));
        }

        log.info("Created {} transformed journal lines for early closure of loan ID: {}", odooJournalLines.size(), loanId);

        return odooJournalLines;
    }

    /**
     * Validate that all GL accounts referenced in the journal entries exist in Odoo with detailed results. This
     * prevents foreign key constraint violations when creating journal entries.
     *
     * @param journalEntries
     *            List of journal entries to validate
     * @return Map of GL code to validation result (true if exists, false if not)
     */
    private Map<String, Boolean> validateGLAccountsExistInOdooWithDetails(List<JournalEntryOdooSync> journalEntries) {
        Map<String, Boolean> validationResults = new HashMap<>();

        try {
            log.debug("Validating {} journal entries for GL account existence in Odoo with detailed results", journalEntries.size());

            // Array of GL codes that should be skipped during validation
            String[] skipValidationGlCodes = { "Liability Transfer", "Write-off Savings" };

            for (JournalEntryOdooSync entrySync : journalEntries) {
                if (entrySync == null || entrySync.getJournalEntry() == null || entrySync.getJournalEntry().getGlAccount() == null) {
                    log.warn("Skipping validation for null journal entry or GL account");
                    continue;
                }

                String glCode = entrySync.getJournalEntry().getGlAccount().getGlCode();
                String accountName = entrySync.getJournalEntry().getGlAccount().getName();

                if (glCode == null || glCode.trim().isEmpty()) {
                    log.error("Journal entry {} has null or empty GL code", entrySync.getJournalEntry().getId());
                    validationResults.put("NULL_GL_CODE", false);
                    continue;
                }

                // Skip if already validated
                if (validationResults.containsKey(glCode)) {
                    continue;
                }

                // Check if this GL code should be skipped during validation
                boolean skipValidation = false;
                for (String skipCode : skipValidationGlCodes) {
                    if (skipCode.equals(glCode) || skipCode.equals(accountName)) {
                        log.debug("Skipping validation for GL code '{}' as it's in the skip list", glCode);
                        validationResults.put(glCode, true); // Mark as valid since it's skipped
                        skipValidation = true;
                        break;
                    }
                }

                if (skipValidation) {
                    continue;
                }

                // Check if account exists in Odoo
                boolean accountExists = odooJournalEntryService.doesAccountExistInOdoo(glCode);
                validationResults.put(glCode, accountExists);

                if (!accountExists) {
                    log.error("GL Account with code '{}' and name '{}' does not exist in Odoo", glCode, accountName);
                } else {
                    log.debug("GL Account with code '{}' validated successfully in Odoo", glCode);
                }
            }

            long validCount = validationResults.values().stream().mapToLong(valid -> valid ? 1 : 0).sum();
            long totalCount = validationResults.size();
            log.debug("GL Account validation completed: {}/{} accounts valid", validCount, totalCount);

            return validationResults;

        } catch (Exception e) {
            log.error("Error validating GL accounts in Odoo", e);
            validationResults.put("VALIDATION_ERROR", false);
            return validationResults;
        }
    }

    /**
     * Validate that all GL accounts referenced in the journal entries exist in Odoo. This prevents foreign key
     * constraint violations when creating journal entries.
     *
     * @param journalEntries
     *            List of journal entries to validate
     * @return true if all GL accounts exist in Odoo, false otherwise
     */
    private boolean validateGLAccountsExistInOdoo(List<JournalEntryOdooSync> journalEntries) {
        Map<String, Boolean> validationResults = validateGLAccountsExistInOdooWithDetails(journalEntries);
        return validationResults.values().stream().allMatch(Boolean::booleanValue);
    }

    /**
     * Helper method to create a journal line map for Odoo posting.
     *
     * @param accountName
     *            The name of the account
     * @param accountType
     *            The type/category of the account
     * @param debitCredit
     *            "DR" for debit, "CR" for credit
     * @param amount
     *            The amount for this line
     * @param glCode
     *            The GL account code
     * @return Map representing a journal line for Odoo
     */
    private Map<String, Object> createOdooJournalLine(String accountName, String accountType, String debitCredit, BigDecimal amount,
            String glCode) {
        Map<String, Object> journalLine = new HashMap<>();
        journalLine.put("account_name", accountName);
        journalLine.put("account_type", accountType);
        journalLine.put("debit_credit", debitCredit);
        journalLine.put("amount", amount);
        journalLine.put("gl_code", glCode);

        return journalLine;
    }

    /**
     * Process journal entries for a loan with individual entry tracking
     */
    private EntryProcessingResult processJournalEntriesForLoan(Long loanId, List<JournalEntryOdooSync> loanEntries) {
        try {
            // Try the enhanced service method that provides individual entry tracking
            EntryProcessingResult result = odooJournalEntryService.postJournalEntriesForLoanWithTracking(loanId, loanEntries);

            // Mark individual entries as posted or failed based on the detailed result
            for (Long successfulEntryId : result.getSuccessfulEntryIds()) {
                Long moveId = result.getJournalToMoveMap().isEmpty() ? 0L : result.getJournalToMoveMap().values().iterator().next();
                journalEntryOdooTrackingService.markAsPosted(successfulEntryId, moveId);
            }

            for (Map.Entry<Long, String> failedEntry : result.getFailedEntryIds().entrySet()) {
                journalEntryOdooTrackingService.markAsFailed(failedEntry.getKey(), failedEntry.getValue());
            }

            return result;
        } catch (Exception e) {
            // If enhanced method fails, fall back to original method for consistency
            log.warn("Enhanced processing failed for loan {}, falling back to original method: {}", loanId, e.getMessage());

            try {
                // Use original method as fallback
                Map<Integer, Long> journalToMoveMap = odooJournalEntryService.postJournalEntriesForLoan(loanId, loanEntries);

                if (!journalToMoveMap.isEmpty()) {
                    // Mark all entries as posted (original behavior)
                    Long firstMoveId = journalToMoveMap.values().iterator().next();
                    for (JournalEntryOdooSync sync : loanEntries) {
                        journalEntryOdooTrackingService.markAsPosted(sync.getJournalEntry().getId(), firstMoveId);
                    }
                    return new EntryProcessingResult(
                            loanEntries.stream().map(sync -> sync.getJournalEntry().getId()).collect(Collectors.toList()), Map.of(),
                            journalToMoveMap.size(), journalToMoveMap);
                } else {
                    // No moves created - this will be handled by the catch block above
                    throw new RuntimeException("Failed to create any moves in Odoo for loan " + loanId);
                }
            } catch (Exception fallbackException) {
                // Both methods failed - let the exception bubble up
                throw fallbackException;
            }
        }
    }

    /**
     * Process journal entries for a business event with individual entry tracking
     */
    private EntryProcessingResult processJournalEntriesForBusinessEvent(String businessEventType, List<JournalEntryOdooSync> entries) {
        try {
            // Try the enhanced service method that provides individual entry tracking
            EntryProcessingResult result = odooJournalEntryService.postJournalEntriesForBusinessEventWithTracking(businessEventType,
                    entries);

            // Mark individual entries as posted or failed based on the detailed result
            for (Long successfulEntryId : result.getSuccessfulEntryIds()) {
                Long moveId = result.getJournalToMoveMap().isEmpty() ? 0L : result.getJournalToMoveMap().values().iterator().next();
                journalEntryOdooTrackingService.markAsPosted(successfulEntryId, moveId);
            }

            for (Map.Entry<Long, String> failedEntry : result.getFailedEntryIds().entrySet()) {
                journalEntryOdooTrackingService.markAsFailed(failedEntry.getKey(), failedEntry.getValue());
            }

            return result;
        } catch (Exception e) {
            // If enhanced method fails, fall back to original method for consistency
            log.warn("Enhanced processing failed for business event {}, falling back to original method: {}", businessEventType,
                    e.getMessage());

            try {
                // Use original method as fallback
                Map<Integer, Long> journalToMoveMap = odooJournalEntryService.postJournalEntriesForBusinessEvent(businessEventType,
                        entries);

                if (!journalToMoveMap.isEmpty()) {
                    // Mark all entries as posted (original behavior)
                    Long firstMoveId = journalToMoveMap.values().iterator().next();
                    for (JournalEntryOdooSync sync : entries) {
                        journalEntryOdooTrackingService.markAsPosted(sync.getJournalEntry().getId(), firstMoveId);
                    }
                    return new EntryProcessingResult(
                            entries.stream().map(sync -> sync.getJournalEntry().getId()).collect(Collectors.toList()), Map.of(),
                            journalToMoveMap.size(), journalToMoveMap);
                } else {
                    // No moves created - this will be handled by the catch block above
                    throw new RuntimeException("Failed to create any moves in Odoo for business event " + businessEventType);
                }
            } catch (Exception fallbackException) {
                // Both methods failed - let the exception bubble up
                throw fallbackException;
            }
        }
    }

    /**
     * Creates a FailedEntryDetail object from a JournalEntryOdooSync and error message. Helper method to reduce code
     * duplication when collecting failed entry details for Slack notification.
     *
     * @param sync
     *            The JournalEntryOdooSync object containing entry details
     * @param errorMsg
     *            The error message describing the failure
     * @return A FailedEntryDetail object populated with the entry details and error message
     */
    private FailedEntryDetail createFailedEntryDetail(JournalEntryOdooSync sync, String errorMsg) {
        return FailedEntryDetail.builder().journalEntryId(sync.getJournalEntry().getId()).loanId(sync.getLoanId())
                .businessEventType(sync.getBusinessEventType())
                .glAccountCode(sync.getJournalEntry().getGlAccount() != null ? sync.getJournalEntry().getGlAccount().getGlCode() : null)
                .glAccountName(sync.getJournalEntry().getGlAccount() != null ? sync.getJournalEntry().getGlAccount().getName() : null)
                .amount(sync.getJournalEntry().getAmount()).transactionDate(sync.getJournalEntry().getTransactionDate())
                .errorMessage(errorMsg).build();
    }
}
