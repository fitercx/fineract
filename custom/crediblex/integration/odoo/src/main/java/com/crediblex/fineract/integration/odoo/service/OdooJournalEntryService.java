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
package com.crediblex.fineract.integration.odoo.service;

import com.crediblex.fineract.accounting.journalentry.service.LOCAccountingHelper;
import com.crediblex.fineract.integration.odoo.client.OdooApiClient;
import com.crediblex.fineract.integration.odoo.domain.JournalEntryOdooSync;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Service for posting Fineract journal entries to Odoo
 */
@Service
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(name = "odoo.enabled", havingValue = "true")
public class OdooJournalEntryService {

    private static final String OVERDUE_INTEREST_RECEIVABLE_GL_CODE = LOCAccountingHelper.OVERDUE_INTEREST_RECEIVABLE_GL_CODE;

    private final OdooApiClient odooApiClient;
    private final OdooIntegrationReadPlatformService odooIntegrationService;
    private final JdbcTemplate jdbcTemplate;

    /**
     * Post a Fineract journal entry to Odoo which are not tied to a loan i.e. cash margin journal entries
     */
    public Long postJournalEntryToOdoo(JournalEntry fineractEntry) {
        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                throw new RuntimeException("Odoo authentication failed - check credentials and connection settings");
            }

            // Get journal ID based on GL account code, transaction type and debit flag
            String fineractAccountCode = fineractEntry.getGlAccount().getGlCode();

            boolean isDebit = fineractEntry.isDebitEntry();

            Integer journalId = odooIntegrationService.getJournalIdForGlCode(fineractAccountCode, null, isDebit, null);
            if (journalId == null) {
                log.info("Skipping journal entry {} with GL code {}, business event type {} and isDebit {} - no journal mapping found",
                        fineractEntry.getId(), fineractAccountCode, null, isDebit);
                return null; // Skip instead of throwing error
            }

            // Get account mapping
            Integer odooAccountId = odooIntegrationService.getOdooAccountId(fineractAccountCode);
            if (odooAccountId == null) {
                throw new RuntimeException(String.format(
                        "Could not map Fineract GL account '%s' to Odoo account - account may not exist in Odoo chart of accounts",
                        fineractAccountCode));
            }

            // Create the account move
            Map<String, Object> moveValues = buildAccountMoveValues(fineractEntry, journalId, odooAccountId);

            Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);
            if (odooMoveId == null) {
                throw new RuntimeException(
                        String.format("Failed to create account move in Odoo for journal entry %d - check move data and Odoo permissions",
                                fineractEntry.getId()));
            }

            // Post the move (from draft to posted state)
            Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
            if (!posted) {
                log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
                // Still return the ID as the move was created successfully
            }

            log.info("Successfully posted Fineract journal entry {} to Odoo as move {}", fineractEntry.getId(), odooMoveId);

            return odooMoveId;

        } catch (RuntimeException e) {
            // Re-throw our specific exceptions
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error while posting journal entry {} to Odoo", fineractEntry.getId(), e);
            throw new RuntimeException(
                    String.format("Unexpected error posting journal entry %d to Odoo: %s", fineractEntry.getId(), e.getMessage()), e);
        }
    }

    /**
     * Build the account move values for Odoo - unified method for single and multiple journal entries
     */
    private Map<String, Object> buildAccountMoveValues(List<JournalEntry> journalEntries, Integer journalId, Long loanId,
            boolean consolidateLines, String businessEventType) {
        Map<String, Object> moveValues = new HashMap<>();

        if (journalEntries.isEmpty()) {
            throw new IllegalArgumentException("Journal entries list cannot be empty");
        }

        // Use the first entry's date as move date
        JournalEntry firstEntry = journalEntries.get(0);
        moveValues.put("journal_id", journalId);
        moveValues.put("date", firstEntry.getTransactionDate().format(DateTimeFormatter.ISO_LOCAL_DATE));

        // Determine the effective loan ID for labelling (provided directly, or derived from the entry's transaction)
        Long effectiveLoanId = loanId != null ? loanId : getLoanIdFromTransactionId(firstEntry.getLoanTransactionId());

        // Build reference using the client name and loan ID
        if (journalEntries.size() == 1) {
            moveValues.put("ref", buildClientLoanLabel(effectiveLoanId));
            moveValues.put("narration", buildNarration(firstEntry));
        } else {
            moveValues.put("ref", buildClientLoanLabel(effectiveLoanId));
            moveValues.put("narration", buildLoanNarration(loanId, journalEntries));
        }

        // Add loan_id if available
        if (loanId != null) {
            // TODO: Add x_studio_loan_id_new && x_sme_id fields later
            // moveValues.put("x_studio_loan_id_new", loanId);
            // String clientName = getClientNameFromLoanId(loanId);
            // if (clientName != null) {
            // moveValues.put("x_sme_id", clientName);
            // }

            moveValues.put("x_studio_lms_loan_id", loanId);
            String clientName = getClientNameFromLoanId(loanId);
            if (clientName != null) {
                moveValues.put("x_studio_lms_customer_name", clientName);
            }
        } else if (firstEntry.getLoanTransactionId() != null) {
            // Extract loan ID from the journal entry if not provided
            Long extractedLoanId = getLoanIdFromTransactionId(firstEntry.getLoanTransactionId());
            if (extractedLoanId != null) {
                // moveValues.put("x_studio_loan_id_new", extractedLoanId);
                moveValues.put("x_studio_lms_loan_id", extractedLoanId);
            }
        }

        // Build line items based on consolidation preference
        List<Object> lines;
        if (consolidateLines && journalEntries.size() > 1) {
            lines = buildConsolidatedMoveLines(journalEntries, effectiveLoanId, businessEventType);
        } else if (journalEntries.size() == 1) {
            // For single entries, we need to get the account ID
            String accountCode = firstEntry.getGlAccount().getGlCode();
            Integer accountId = odooIntegrationService.getOdooAccountId(accountCode);
            if (accountId == null) {
                throw new RuntimeException(String.format("Could not map Fineract GL account '%s' to Odoo account", accountCode));
            }
            lines = buildMoveLines(firstEntry, accountId, effectiveLoanId, businessEventType);
        } else {
            // Multiple entries but no consolidation - treat each separately
            lines = buildConsolidatedMoveLines(journalEntries, effectiveLoanId, businessEventType);
        }

        moveValues.put("line_ids", lines);
        return moveValues;
    }

    /**
     * Build account move values for a single journal entry
     */
    private Map<String, Object> buildAccountMoveValues(JournalEntry fineractEntry, Integer journalId, Integer accountId) {
        return buildAccountMoveValues(List.of(fineractEntry), journalId, null, false, null);
    }

    /**
     * Build account move values for multiple journal entries of a loan
     */
    private Map<String, Object> buildAccountMoveValuesForLoan(Long loanId, List<JournalEntry> journalEntries, Integer journalId,
            String businessEventType) {
        return buildAccountMoveValues(journalEntries, journalId, loanId, true, businessEventType);
    }

    /**
     * Build move lines for the journal entry This creates balanced debit and credit entries
     */
    private List<Object> buildMoveLines(JournalEntry fineractEntry, Integer accountId, Long loanId, String businessEventType) {
        List<Object> lines = new ArrayList<>();
        BigDecimal amount = fineractEntry.getAmount();

        // Determine if this is a debit or credit entry
        boolean isDebit = fineractEntry.isDebitEntry();

        String entryLabel = resolveLineLabel(loanId, businessEventType, fineractEntry.getTransactionDate(), buildEntryLabel(fineractEntry));

        if (isDebit) {
            // Debit line
            Map<String, Object> debitLine = new HashMap<>();
            debitLine.put("account_id", accountId);
            debitLine.put("debit", amount);
            debitLine.put("credit", BigDecimal.ZERO);
            debitLine.put("name", entryLabel);

            // Credit line (balancing entry) - you might need to determine this based on business logic
            Map<String, Object> creditLine = new HashMap<>();
            creditLine.put("account_id", getBalancingAccountId(fineractEntry));
            creditLine.put("debit", BigDecimal.ZERO);
            creditLine.put("credit", amount);
            creditLine.put("name", entryLabel);

            // Add lines using Odoo's line creation format: (0, 0, values)
            lines.add(Arrays.asList(0, 0, debitLine));
            lines.add(Arrays.asList(0, 0, creditLine));

        } else {
            // Credit line
            Map<String, Object> creditLine = new HashMap<>();
            creditLine.put("account_id", accountId);
            creditLine.put("debit", BigDecimal.ZERO);
            creditLine.put("credit", amount);
            creditLine.put("name", entryLabel);

            // Debit line (balancing entry)
            Map<String, Object> debitLine = new HashMap<>();
            debitLine.put("account_id", getBalancingAccountId(fineractEntry));
            debitLine.put("debit", amount);
            debitLine.put("credit", BigDecimal.ZERO);
            debitLine.put("name", entryLabel);

            // Add lines using Odoo's line creation format: (0, 0, values)
            lines.add(Arrays.asList(0, 0, creditLine));
            lines.add(Arrays.asList(0, 0, debitLine));
        }

        return lines;
    }

    /**
     * Get balancing account ID This is a simplified implementation - you should implement proper logic based on your
     * chart of accounts and business rules
     */
    private Integer getBalancingAccountId(JournalEntry fineractEntry) {
        // TODO: Implement proper balancing account logic
        // For now, return a default suspense/clearing account ID
        // You should map this to an actual account in your Odoo instance

        // This could be based on:
        // - Transaction type
        // - Office/branch
        // - Product type
        // - etc.

        return 999999; // Replace with actual account ID from your Odoo instance
    }

    /**
     * Build narration/memo for the move
     */
    private String buildNarration(JournalEntry fineractEntry) {
        StringBuilder narration = new StringBuilder();
        narration.append("Fineract Journal Entry ID: ").append(fineractEntry.getId());

        if (fineractEntry.getDescription() != null && !fineractEntry.getDescription().trim().isEmpty()) {
            narration.append("\nDescription: ").append(fineractEntry.getDescription());
        }

        if (fineractEntry.getReferenceNumber() != null && !fineractEntry.getReferenceNumber().trim().isEmpty()) {
            narration.append("\nReference: ").append(fineractEntry.getReferenceNumber());
        }

        // Add transaction context if available
        if (fineractEntry.getLoanTransactionId() != null) {
            narration.append("\nLoan Transaction ID: ").append(fineractEntry.getLoanTransactionId());
        }

        if (fineractEntry.getSavingsTransactionId() != null) {
            narration.append("\nSavings Transaction ID: ").append(fineractEntry.getSavingsTransactionId());
        }

        return narration.toString();
    }

    /**
     * Validate if a journal entry can be posted to Odoo
     */
    public boolean canPostToOdoo(JournalEntry fineractEntry) {
        if (fineractEntry == null) {
            return false;
        }

        if (fineractEntry.getGlAccount() == null || fineractEntry.getGlAccount().getGlCode() == null) {
            log.warn("Journal entry {} has no GL account or GL code", fineractEntry.getId());
            return false;
        }

        if (fineractEntry.getAmount() == null || fineractEntry.getAmount().compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("Journal entry {} has invalid amount: {}", fineractEntry.getId(), fineractEntry.getAmount());
            return false;
        }

        if (fineractEntry.getTransactionDate() == null) {
            log.warn("Journal entry {} has no transaction date", fineractEntry.getId());
            return false;
        }

        return true;
    }

    /**
     * Post multiple journal entries for a loan as grouped account moves in Odoo Groups entries by their target journal
     * based on GL codes
     */
    public Map<Integer, Long> postJournalEntriesForLoan(Long loanId, List<JournalEntryOdooSync> journalEntryOdooSyncs) {
        Map<Integer, Long> journalToMoveMap = new HashMap<>();

        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                throw new RuntimeException(
                        "Odoo authentication failed for loan " + loanId + " - check credentials and connection settings");
            }

            // Group journal entries by target journal
            List<JournalEntry> journalEntries = journalEntryOdooSyncs.stream().map(JournalEntryOdooSync::getJournalEntry).toList();

            // Validate all entries
            for (JournalEntry entry : journalEntries) {
                if (!canPostToOdoo(entry)) {
                    throw new RuntimeException(
                            String.format("Journal entry %d for loan %d failed validation - check GL account, amount, or transaction date",
                                    entry.getId(), loanId));
                }
            }

            // Group entries by journal using business event type from tracking records
            Map<MoveGroupKey, List<JournalEntry>> entriesByJournal = groupEntriesByJournal(journalEntryOdooSyncs, loanId);

            if (entriesByJournal.isEmpty()) {
                log.info("No journal entries with valid mappings found for loan {} - all entries skipped", loanId);
                return journalToMoveMap; // Return empty map
            }

            // Create separate account moves for each journal
            for (Map.Entry<MoveGroupKey, List<JournalEntry>> journalGroup : entriesByJournal.entrySet()) {
                Integer journalId = journalGroup.getKey().journalId();
                List<JournalEntry> entries = journalGroup.getValue();
                String businessEventType = resolveBusinessEventType(journalEntryOdooSyncs, entries);

                // Create the account move with multiple lines for this journal
                Map<String, Object> moveValues = buildAccountMoveValuesForLoan(loanId, entries, journalId, businessEventType);

                Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);
                if (odooMoveId == null) {
                    throw new RuntimeException(String.format(
                            "Failed to create account move in Odoo for loan %d and journal %d - check move data and Odoo permissions",
                            loanId, journalId));
                }

                // Post the move (from draft to posted state)
                Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
                if (!posted) {
                    log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
                    // Continue anyway as the move was created
                }

                journalToMoveMap.put(journalId, odooMoveId);
                log.info("Successfully posted {} journal entries for loan {} to Odoo journal {} as move {}", entries.size(), loanId,
                        journalId, odooMoveId);
            }

            // Log summary of skipped entries
            int totalEntries = journalEntries.size();
            int processedEntries = entriesByJournal.values().stream().mapToInt(List::size).sum();
            int skippedEntries = totalEntries - processedEntries;

            if (skippedEntries > 0) {
                log.info("Processed {} entries, skipped {} entries without journal mappings for loan {}", processedEntries, skippedEntries,
                        loanId);
            }

            return journalToMoveMap;

        } catch (RuntimeException e) {
            // Re-throw our specific exceptions
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error while posting journal entries for loan {} to Odoo", loanId, e);
            throw new RuntimeException(
                    String.format("Unexpected error posting journal entries for loan %d to Odoo: %s", loanId, e.getMessage()), e);
        }
    }

    /**
     * Odoo move a journal entry belongs to: one move per target journal, except foreclosure refund entries which get
     * their own move on the same journal so each move balances on its own.
     */
    record MoveGroupKey(Integer journalId, boolean foreclosureRefund) {

        static MoveGroupKey of(Integer journalId, String businessEventType) {
            return new MoveGroupKey(journalId, JournalEntryOdooTrackingService.EARLY_CLOSURE_REFUND_EVENT.equals(businessEventType));
        }
    }

    /**
     * Group journal entries by their target move based on GL codes, business event type, debit flag and loan ID
     */
    private Map<MoveGroupKey, List<JournalEntry>> groupEntriesByJournal(List<JournalEntryOdooSync> journalEntryOdooSyncs, Long loanId) {
        Map<MoveGroupKey, List<JournalEntry>> groupedEntries = new HashMap<>();

        for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
            JournalEntry entry = sync.getJournalEntry();
            String glCode = entry.getGlAccount().getGlCode();

            // Use the business event type from the tracking record
            String businessEventType = sync.getBusinessEventType();
            boolean isDebit = entry.isDebitEntry();

            Integer journalId = odooIntegrationService.getJournalIdForGlCode(glCode, businessEventType, isDebit, loanId);

            if (journalId != null) {
                groupedEntries.computeIfAbsent(MoveGroupKey.of(journalId, businessEventType), k -> new ArrayList<>()).add(entry);
                log.debug("Assigned journal entry {} (GL: {}, business event type: {}, isDebit: {}, loanId: {}) to journal {}",
                        entry.getId(), glCode, businessEventType, isDebit, loanId, journalId);
            } else {
                log.info(
                        "Skipping journal entry {} with GL code {}, business event type {}, isDebit {} and loanId {} - no journal mapping found",
                        entry.getId(), glCode, businessEventType, isDebit, loanId);
            }
        }

        return groupedEntries;
    }

    /**
     * Build consolidated move lines from multiple journal entries
     */
    private List<Object> buildConsolidatedMoveLines(List<JournalEntry> journalEntries, Long loanId, String businessEventType) {
        return buildConsolidatedMoveLines(journalEntries, loanId, businessEventType, null);
    }

    private List<Object> buildConsolidatedMoveLines(List<JournalEntry> journalEntries, Long loanId, String businessEventType,
            String lineLabel) {
        List<Object> lines = new ArrayList<>();

        Long consolidatedLoanId = loanId != null ? loanId
                : (journalEntries.isEmpty() ? null : getLoanIdFromTransactionId(journalEntries.get(0).getLoanTransactionId()));
        LocalDate transactionDate = journalEntries.isEmpty() ? null : journalEntries.get(0).getTransactionDate();
        String consolidatedLabel = lineLabel != null ? lineLabel
                : resolveLineLabel(consolidatedLoanId, businessEventType, transactionDate, buildClientLoanLabel(consolidatedLoanId));

        // Group by account and type to consolidate amounts
        Map<String, Map<String, BigDecimal>> accountAmounts = new HashMap<>();

        for (JournalEntry entry : journalEntries) {
            String accountCode = entry.getGlAccount().getGlCode();
            Integer accountId = odooIntegrationService.getOdooAccountId(accountCode);

            if (accountId == null) {
                String errorMsg = String.format(
                        "Could not map GL account '%s' to Odoo account ID for entry %d. Check account mapping configuration.", accountCode,
                        entry.getId());
                log.error(errorMsg);
                throw new RuntimeException(errorMsg);
            }

            // Additional validation: verify account exists in Odoo
            if (!doesAccountExistInOdoo(accountCode)) {
                String errorMsg = String.format(
                        "GL account '%s' (mapped to account ID %d) does not exist in Odoo for entry %d. Account may have been deleted or archived.",
                        accountCode, accountId, entry.getId());
                log.error(errorMsg);
                throw new RuntimeException(errorMsg);
            }

            String accountKey = accountId.toString();
            accountAmounts.putIfAbsent(accountKey, new HashMap<>());
            Map<String, BigDecimal> amounts = accountAmounts.get(accountKey);

            if (entry.isDebitEntry()) {
                amounts.merge("debit", entry.getAmount(), BigDecimal::add);
            } else {
                amounts.merge("credit", entry.getAmount(), BigDecimal::add);
            }

            log.debug("Processed journal entry {} with GL code '{}' mapped to account ID {}", entry.getId(), accountCode, accountId);
        }

        // Check if we have overdue interest charges (GL code 100030) to add additional LPI entries
        BigDecimal totalOverdueAmount = BigDecimal.ZERO;
        boolean hasOverdueCharges = false;
        final boolean overduePairSettled = isOverdueReceivableSettledInSameMove(journalEntries);

        for (JournalEntry entry : journalEntries) {
            if (!overduePairSettled && OVERDUE_INTEREST_RECEIVABLE_GL_CODE.equals(entry.getGlAccount().getGlCode())) {
                totalOverdueAmount = totalOverdueAmount.add(entry.getAmount());
                hasOverdueCharges = true;
            }
        }

        // Create move lines from consolidated amounts
        for (Map.Entry<String, Map<String, BigDecimal>> accountEntry : accountAmounts.entrySet()) {
            Integer accountId = Integer.valueOf(accountEntry.getKey());
            Map<String, BigDecimal> amounts = accountEntry.getValue();

            BigDecimal debitAmount = amounts.getOrDefault("debit", BigDecimal.ZERO);
            BigDecimal creditAmount = amounts.getOrDefault("credit", BigDecimal.ZERO);

            // Net the amounts
            BigDecimal netAmount = debitAmount.subtract(creditAmount);

            if (netAmount.compareTo(BigDecimal.ZERO) != 0) {
                Map<String, Object> line = new HashMap<>();
                line.put("account_id", accountId);

                if (netAmount.compareTo(BigDecimal.ZERO) > 0) {
                    line.put("debit", netAmount);
                    line.put("credit", BigDecimal.ZERO);
                } else {
                    line.put("debit", BigDecimal.ZERO);
                    line.put("credit", netAmount.abs());
                }

                line.put("name", consolidatedLabel);

                // Add line using Odoo's line creation format: (0, 0, values)
                lines.add(Arrays.asList(0, 0, line));
            }
        }

        // Consolidation nets a settled 100030 pair to nothing, but finance wants both lines on the move
        if (overduePairSettled) {
            addOverdueReceivablePair(lines, journalEntries, consolidatedLabel);
        }

        // Add additional entries for overdue interest charges (GL code 100030)
        if (hasOverdueCharges && totalOverdueAmount.compareTo(BigDecimal.ZERO) > 0) {
            log.info("Adding LPI entries for overdue interest charges totaling: {}", totalOverdueAmount);

            // 1. Over Due Interest Charge Receivable (Current Asset, DR, 100030)
            Integer overdueReceivableAccountId = odooIntegrationService.getOdooAccountId(OVERDUE_INTEREST_RECEIVABLE_GL_CODE);
            if (overdueReceivableAccountId != null) {
                Map<String, Object> debitLine = new HashMap<>();
                debitLine.put("account_id", overdueReceivableAccountId);
                debitLine.put("debit", totalOverdueAmount);
                debitLine.put("credit", BigDecimal.ZERO);
                debitLine.put("name", consolidatedLabel);
                lines.add(Arrays.asList(0, 0, debitLine));
            } else {
                log.warn("Could not find Odoo account mapping for GL code 100030 (Over Due Interest Charge Receivable)");
            }

            // 2. Over Due Interest - LPI - RBF (Revenue, CR, 300015)
            Integer lpiRevenueAccountId = odooIntegrationService.getOdooAccountId("300015");
            if (lpiRevenueAccountId != null) {
                Map<String, Object> creditLine = new HashMap<>();
                creditLine.put("account_id", lpiRevenueAccountId);
                creditLine.put("debit", BigDecimal.ZERO);
                creditLine.put("credit", totalOverdueAmount);
                creditLine.put("name", consolidatedLabel);
                lines.add(Arrays.asList(0, 0, creditLine));
            } else {
                log.warn("Could not find Odoo account mapping for GL code 300015 (Over Due Interest - LPI - RBF)");
            }
        }

        return lines;
    }

    /**
     * Invoice Financing books LPI income (300014) itself and posts 100030 on both sides. Such a pair must not trigger
     * the RBF lines (DR 100030 / CR 300015) added for a one-sided 100030.
     */
    static boolean isOverdueReceivableSettledInSameMove(List<JournalEntry> journalEntries) {
        final BigDecimal debit = sumOverdueReceivable(journalEntries, true);
        return debit.signum() > 0 && debit.compareTo(sumOverdueReceivable(journalEntries, false)) == 0;
    }

    private static BigDecimal sumOverdueReceivable(List<JournalEntry> journalEntries, boolean debit) {
        return journalEntries.stream().filter(entry -> OVERDUE_INTEREST_RECEIVABLE_GL_CODE.equals(entry.getGlAccount().getGlCode()))
                .filter(entry -> entry.isDebitEntry() == debit).map(JournalEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void addOverdueReceivablePair(List<Object> lines, List<JournalEntry> journalEntries, String label) {
        final Integer accountId = odooIntegrationService.getOdooAccountId(OVERDUE_INTEREST_RECEIVABLE_GL_CODE);
        if (accountId == null) {
            log.warn("Could not find Odoo account mapping for GL code {}; its balanced pair is left out of the move",
                    OVERDUE_INTEREST_RECEIVABLE_GL_CODE);
            return;
        }
        final BigDecimal amount = sumOverdueReceivable(journalEntries, true);
        lines.add(Arrays.asList(0, 0, Map.of("account_id", accountId, "debit", amount, "credit", BigDecimal.ZERO, "name", label)));
        lines.add(Arrays.asList(0, 0, Map.of("account_id", accountId, "debit", BigDecimal.ZERO, "credit", amount, "name", label)));
    }

    /**
     * Build narration for loan entries
     */
    private String buildLoanNarration(Long loanId, List<JournalEntry> journalEntries) {
        StringBuilder narration = new StringBuilder();
        narration.append("Loan ID: ").append(loanId);
        narration.append("\nJournal Entries: ");

        journalEntries.forEach(entry -> {
            narration.append("\n- JE ").append(entry.getId());
            if (entry.getDescription() != null && !entry.getDescription().trim().isEmpty()) {
                narration.append(": ").append(entry.getDescription());
            }
            String entryType = entry.isDebitEntry() ? "DEBIT" : "CREDIT";
            narration.append(" (").append(entryType).append(" ").append(entry.getAmount()).append(")");
        });

        return narration.toString();
    }

    /**
     * Get loan ID from loan transaction ID
     */
    private Long getLoanIdFromTransactionId(Long loanTransactionId) {
        if (loanTransactionId == null) {
            return null;
        }

        try {
            String sql = "SELECT loan_id FROM m_loan_transaction WHERE id = ?";
            List<Long> loanIds = jdbcTemplate.queryForList(sql, Long.class, loanTransactionId);
            return loanIds.isEmpty() ? null : loanIds.get(0);
        } catch (Exception e) {
            log.warn("Failed to get loan ID for transaction ID: {}", loanTransactionId, e);
            return null;
        }
    }

    /**
     * Build a label combining the client name and loan ID, used for move references and line labels.
     */
    private String buildClientLoanLabel(Long loanId) {
        String clientName = getClientNameFromLoanId(loanId);
        if (clientName != null && loanId != null) {
            return clientName + " - Loan " + loanId;
        }
        if (loanId != null) {
            return "Loan " + loanId;
        }
        return "Journal Entry";
    }

    /**
     * Prefer finance-structured line label for supported loan events; otherwise keep the provided fallback.
     */
    private String resolveLineLabel(Long loanId, String businessEventType, LocalDate transactionDate, String fallbackLabel) {
        String structured = OdooJournalLineLabelBuilder.build(getClientNameFromLoanId(loanId), businessEventType, transactionDate,
                getLoanProductShortName(loanId), loanId);
        return structured != null ? structured : fallbackLabel;
    }

    private String resolveBusinessEventType(List<JournalEntryOdooSync> syncs, List<JournalEntry> entries) {
        if (syncs == null || entries == null || entries.isEmpty()) {
            return null;
        }
        Set<Long> entryIds = entries.stream().map(JournalEntry::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        return syncs.stream().filter(sync -> sync.getJournalEntry() != null && entryIds.contains(sync.getJournalEntry().getId()))
                .map(JournalEntryOdooSync::getBusinessEventType).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private String getLoanProductShortName(Long loanId) {
        if (loanId == null) {
            return null;
        }
        try {
            String sql = "SELECT lp.short_name FROM m_loan l JOIN m_product_loan lp ON l.product_id = lp.id WHERE l.id = ?";
            List<String> shortNames = jdbcTemplate.queryForList(sql, String.class, loanId);
            return shortNames.isEmpty() ? null : shortNames.get(0);
        } catch (Exception e) {
            log.warn("Failed to get loan product short name for loan ID: {}", loanId, e);
            return null;
        }
    }

    /**
     * Build a line label for a journal entry, preferring the entry description and falling back to the client name and
     * loan ID derived from the entry's loan transaction.
     */
    private String buildEntryLabel(JournalEntry fineractEntry) {
        if (fineractEntry.getDescription() != null && !fineractEntry.getDescription().trim().isEmpty()) {
            return fineractEntry.getDescription();
        }
        Long loanId = getLoanIdFromTransactionId(fineractEntry.getLoanTransactionId());
        return buildClientLoanLabel(loanId);
    }

    /**
     * Get client name from loan ID
     */
    private String getClientNameFromLoanId(Long loanId) {
        if (loanId == null) {
            return null;
        }

        try {
            String sql = "SELECT c.display_name FROM m_client c " + "JOIN m_loan l ON l.client_id = c.id " + "WHERE l.id = ?";
            List<String> clientNames = jdbcTemplate.queryForList(sql, String.class, loanId);
            return clientNames.isEmpty() ? null : clientNames.get(0);
        } catch (Exception e) {
            log.warn("Failed to get client name for loan ID: {}", loanId, e);
            return null;
        }
    }

    /**
     * Post accrual journal entries directly to Odoo without creating Fineract journal entry records. Creates debit and
     * credit journal lines on-the-fly and posts them to Odoo.
     */
    public Long postAccrualJournalEntriesToOdoo(Long loanId, String transactionId, java.time.LocalDate transactionDate, String description,
            BigDecimal accrualAmount, String creditGLCode, String debitGLCode, String OdooJournalCode) {

        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                throw new RuntimeException("Odoo authentication failed - check credentials and connection settings");
            }

            // Get journal ID for accrual entries (you might want to configure this or derive it from business logic)
            // For now, we'll use the debit GL code to determine the journal
            Integer journalId = odooIntegrationService.getJournalIdByOdooCode(OdooJournalCode);
            if (journalId == null) {
                throw new RuntimeException("No journal mapping found for accrual entries with GL code: " + debitGLCode);
            }

            // Get Odoo account IDs for both GL codes
            Integer creditAccountId = odooIntegrationService.getOdooAccountId(creditGLCode);
            if (creditAccountId == null) {
                throw new RuntimeException("Could not map GL account " + creditGLCode + " to Odoo account");
            }

            Integer debitAccountId = odooIntegrationService.getOdooAccountId(debitGLCode);
            if (debitAccountId == null) {
                throw new RuntimeException("Could not map GL account " + debitGLCode + " to Odoo account");
            }

            // Build account move values
            Map<String, Object> moveValues = buildAccrualMoveValues(loanId, transactionId, transactionDate, description, accrualAmount,
                    journalId, creditAccountId, debitAccountId);

            // Create the move in Odoo
            Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);
            if (odooMoveId == null) {
                throw new RuntimeException("Failed to create accrual move in Odoo for loan " + loanId);
            }

            // Post the move (from draft to posted state)
            Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
            if (!posted) {
                log.warn("Created accrual move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
            }

            log.info("Successfully posted accrual journal entries to Odoo for loan {} as move {} with amount {}", loanId, odooMoveId,
                    accrualAmount);

            return odooMoveId;

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error while posting accrual entries for loan {} to Odoo", loanId, e);
            throw new RuntimeException("Unexpected error posting accrual entries to Odoo: " + e.getMessage(), e);
        }
    }

    /**
     * Build account move values for accrual journal entries
     */
    private Map<String, Object> buildAccrualMoveValues(Long loanId, String transactionId, java.time.LocalDate transactionDate,
            String description, BigDecimal accrualAmount, Integer journalId, Integer creditAccountId, Integer debitAccountId) {

        Map<String, Object> moveValues = new HashMap<>();
        moveValues.put("journal_id", journalId);
        moveValues.put("date", transactionDate.format(DateTimeFormatter.ISO_LOCAL_DATE));
        moveValues.put("ref", "Accrual " + transactionId);
        moveValues.put("narration", description);
        moveValues.put("x_studio_loan_id_new", loanId);

        // Add x_studio_lms_loan_id and x_studio_lms_customer_name for consistency with regular moves
        moveValues.put("x_studio_lms_loan_id", loanId);

        // Get client name from loan ID for x_studio_lms_customer_name
        String clientName = getClientNameFromLoanId(loanId);
        if (clientName != null) {
            moveValues.put("x_studio_lms_customer_name", clientName);
        }

        // Create journal lines
        List<Object> lines = new ArrayList<>();
        String lineLabel = resolveLineLabel(loanId, "ACCRUAL", transactionDate, description);

        // Credit line (Interest Income)
        Map<String, Object> creditLine = new HashMap<>();
        creditLine.put("account_id", creditAccountId);
        creditLine.put("debit", BigDecimal.ZERO);
        creditLine.put("credit", accrualAmount);
        creditLine.put("name", lineLabel);

        // Debit line (Interest Receivable for RBF/PF; Deferred Interest Income for RF/ID)
        Map<String, Object> debitLine = new HashMap<>();
        debitLine.put("account_id", debitAccountId);
        debitLine.put("debit", accrualAmount);
        debitLine.put("credit", BigDecimal.ZERO);
        debitLine.put("name", lineLabel);

        // Add lines using Odoo's line creation format: (0, 0, values)
        lines.add(Arrays.asList(0, 0, creditLine));
        lines.add(Arrays.asList(0, 0, debitLine));

        moveValues.put("line_ids", lines);
        return moveValues;
    }

    /**
     * Post multiple journal entries for a business event as grouped account moves in Odoo Groups entries by their
     * target journal based on GL codes
     */
    public Map<Integer, Long> postJournalEntriesForBusinessEvent(String businessEventType,
            List<JournalEntryOdooSync> journalEntryOdooSyncs) {
        Map<Integer, Long> journalToMoveMap = new HashMap<>();

        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                throw new RuntimeException("Odoo authentication failed for business event " + businessEventType
                        + " - check credentials and connection settings");
            }

            // Group journal entries by target journal
            List<JournalEntry> journalEntries = journalEntryOdooSyncs.stream().map(JournalEntryOdooSync::getJournalEntry).toList();

            // Validate all entries
            for (JournalEntry entry : journalEntries) {
                if (!canPostToOdoo(entry)) {
                    throw new RuntimeException(String.format(
                            "Journal entry %d for business event %s failed validation - check GL account, amount, or transaction date",
                            entry.getId(), businessEventType));
                }
            }

            // Group entries by journal using business event type from tracking records
            Map<MoveGroupKey, List<JournalEntry>> entriesByJournal = groupEntriesByJournal(journalEntryOdooSyncs, null);

            if (entriesByJournal.isEmpty()) {
                log.info("No journal entries with valid mappings found for business event {} - all entries skipped", businessEventType);
                return journalToMoveMap; // Return empty map
            }

            // Create separate account moves for each journal
            for (Map.Entry<MoveGroupKey, List<JournalEntry>> journalGroup : entriesByJournal.entrySet()) {
                Integer journalId = journalGroup.getKey().journalId();
                List<JournalEntry> entries = journalGroup.getValue();

                // Create the account move with multiple lines for this journal
                Map<String, Object> moveValues = buildAccountMoveValuesForBusinessEvent(businessEventType, entries, journalId);

                Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);
                if (odooMoveId == null) {
                    throw new RuntimeException(String.format(
                            "Failed to create account move in Odoo for business event %s and journal %d - check move data and Odoo permissions",
                            businessEventType, journalId));
                }

                // Post the move (from draft to posted state)
                Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
                if (!posted) {
                    log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
                }

                journalToMoveMap.put(journalId, odooMoveId);
                log.info("Successfully created and posted account move {} in Odoo for business event {} and journal {}", odooMoveId,
                        businessEventType, journalId);
            }

            // Log summary of skipped entries
            int totalEntries = journalEntries.size();
            int processedEntries = entriesByJournal.values().stream().mapToInt(List::size).sum();
            int skippedEntries = totalEntries - processedEntries;

            if (skippedEntries > 0) {
                log.info("Processed {} entries, skipped {} entries without journal mappings for business event {}", processedEntries,
                        skippedEntries, businessEventType);
            }

            return journalToMoveMap;

        } catch (RuntimeException e) {
            // Re-throw our specific exceptions
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error while posting journal entries for business event {} to Odoo", businessEventType, e);
            throw new RuntimeException(String.format("Unexpected error posting journal entries for business event %s to Odoo: %s",
                    businessEventType, e.getMessage()), e);
        }
    }

    /**
     * Build account move values for business event entries
     */
    private Map<String, Object> buildAccountMoveValuesForBusinessEvent(String businessEventType, List<JournalEntry> entries,
            Integer journalId) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException(
                    "Cannot build account move values for business event " + businessEventType + " - no entries provided");
        }

        // Use the first entry for common values like date
        JournalEntry firstEntry = entries.get(0);

        if (JournalEntryOdooTrackingService.isPostedPerSavingsTransaction(businessEventType)) {
            String label = buildSavingsLabel(firstEntry, businessEventType);
            Map<String, Object> moveValues = new HashMap<>();
            moveValues.put("journal_id", journalId);
            moveValues.put("date", firstEntry.getTransactionDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
            moveValues.put("ref", label);
            moveValues.put("narration", buildNarrationForBusinessEvent(businessEventType, entries));
            moveValues.put("line_ids", buildConsolidatedMoveLines(entries, null, businessEventType, label).toArray());
            return moveValues;
        }

        Long loanId = getLoanIdFromTransactionId(firstEntry.getLoanTransactionId());

        Map<String, Object> moveValues = new HashMap<>();
        moveValues.put("journal_id", journalId);
        moveValues.put("date", firstEntry.getTransactionDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
        moveValues.put("ref", "Business Event: " + businessEventType);
        moveValues.put("narration", buildNarrationForBusinessEvent(businessEventType, entries));

        // Build move lines from all entries
        List<Object> moveLines = buildConsolidatedMoveLines(entries, loanId, businessEventType);
        moveValues.put("line_ids", moveLines.toArray());

        return moveValues;
    }

    private String buildSavingsLabel(JournalEntry entry, String businessEventType) {
        String clientName = null;
        String savingsAccountNo = null;
        if (entry.getSavingsTransactionId() != null) {
            try {
                String sql = "SELECT c.display_name, sa.account_no FROM m_savings_account_transaction st "
                        + "JOIN m_savings_account sa ON sa.id = st.savings_account_id "
                        + "LEFT JOIN m_client c ON c.id = sa.client_id WHERE st.id = ?";
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, entry.getSavingsTransactionId());
                if (!rows.isEmpty()) {
                    clientName = (String) rows.get(0).get("display_name");
                    savingsAccountNo = (String) rows.get(0).get("account_no");
                }
            } catch (Exception e) {
                log.warn("Failed to get client and savings account for savings transaction ID: {}", entry.getSavingsTransactionId(), e);
            }
        }
        return OdooJournalLineLabelBuilder.buildSavings(clientName, businessEventType, entry.getTransactionDate(), savingsAccountNo);
    }

    /**
     * Build narration for business event entries
     */
    private String buildNarrationForBusinessEvent(String businessEventType, List<JournalEntry> entries) {
        StringBuilder narration = new StringBuilder();
        narration.append("Business Event: ").append(businessEventType);

        if (entries.size() == 1) {
            narration.append(" - Entry ID: ").append(entries.get(0).getId());
        } else {
            narration.append(" - ").append(entries.size()).append(" entries");
        }

        return narration.toString();
    }

    /**
     * Posts early closure journal entries to Odoo with transformed account mappings.
     *
     * @param loanId
     *            The loan ID for reference
     * @param transformedJournalLines
     *            The transformed journal lines for early closure
     * @param transactionDate
     *            The transaction date to use for the move
     * @return The Odoo move ID if successful, null otherwise
     */
    public Long postEarlyClosureJournalEntriesToOdoo(Long loanId, List<Map<String, Object>> transformedJournalLines,
            LocalDate transactionDate, String odooJournalCode) {
        try {
            log.info("Posting {} transformed early closure journal lines for loan {} to Odoo", transformedJournalLines.size(), loanId);

            if (transformedJournalLines.isEmpty()) {
                log.warn("No transformed journal lines provided for loan {}", loanId);
                return null;
            }

            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                log.error("Failed to authenticate with Odoo for early closure entries - loan {}", loanId);
                return null;
            }

            // Use the BNK8 journal for early closure entries (journal ID 24)
            Integer journalId = odooIntegrationService.getJournalIdByOdooCode(odooJournalCode);

            // Build account move values using the transformed lines
            Map<String, Object> moveValues = buildAccountMoveValuesForEarlyClosure(loanId, transformedJournalLines, journalId,
                    transactionDate);

            // Create the move in Odoo
            Long moveId = odooApiClient.create(uid, "account.move", moveValues);

            if (moveId != null) {
                // Post the move (from draft to posted state)
                Boolean posted = odooApiClient.postAccountMove(uid, moveId);
                if (!posted) {
                    log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", moveId);
                    // Still return the ID as the move was created successfully
                }

                log.info("Successfully created early closure move in Odoo with ID: {} for loan {}", moveId, loanId);
            } else {
                log.error("Failed to create early closure move in Odoo for loan {}", loanId);
            }

            return moveId;

        } catch (Exception e) {
            log.error("Error posting early closure journal entries to Odoo for loan {}", loanId, e);
            return null;
        }
    }

    /**
     * Build account move values for early closure with transformed journal lines
     */
    private Map<String, Object> buildAccountMoveValuesForEarlyClosure(Long loanId, List<Map<String, Object>> transformedJournalLines,
            Integer journalId, LocalDate transactionDate) {
        Map<String, Object> moveValues = new HashMap<>();

        // Set basic move properties
        moveValues.put("journal_id", journalId);
        moveValues.put("date", transactionDate.format(DateTimeFormatter.ISO_LOCAL_DATE));
        moveValues.put("ref", "Early Closure - Loan ID: " + loanId);
        moveValues.put("narration", "Early closure journal entries for loan " + loanId);

        // Add loan-specific fields like in regular loan journal entries
        moveValues.put("x_studio_lms_loan_id", loanId);
        String clientName = getClientNameFromLoanId(loanId);
        if (clientName != null) {
            moveValues.put("x_studio_lms_customer_name", clientName);
        }

        // Convert transformed journal lines to Odoo move line format
        List<Object> moveLines = new ArrayList<>();
        String lineLabel = resolveLineLabel(loanId, "EARLY_CLOSURE", transactionDate, "Early closure journal entries for loan " + loanId);

        for (Map<String, Object> journalLine : transformedJournalLines) {
            Map<String, Object> moveLine = new HashMap<>();

            // Get account ID from GL code - you might need to implement account lookup
            String glCode = (String) journalLine.get("gl_code");
            Integer accountId = getAccountIdByGlCode(glCode);

            if (accountId != null) {
                moveLine.put("account_id", accountId);
                moveLine.put("name", lineLabel);

                BigDecimal amount = (BigDecimal) journalLine.get("amount");
                String debitCredit = (String) journalLine.get("debit_credit");

                if ("DR".equals(debitCredit)) {
                    moveLine.put("debit", amount);
                    moveLine.put("credit", BigDecimal.ZERO);
                } else {
                    moveLine.put("debit", BigDecimal.ZERO);
                    moveLine.put("credit", amount);
                }

                // Add the line as a "create" command for Odoo
                moveLines.add(Arrays.asList(0, 0, moveLine));
            } else {
                log.warn("Could not find account ID for GL code: {} in early closure for loan {}", glCode, loanId);
            }
        }

        moveValues.put("line_ids", moveLines.toArray());
        return moveValues;
    }

    /**
     * Get Odoo account ID by GL code using the existing integration service
     *
     * @param glCode
     *            The GL code to look up
     * @return The Odoo account ID, or null if not found
     */
    private Integer getAccountIdByGlCode(String glCode) {
        try {
            return odooIntegrationService.getOdooAccountId(glCode);
        } catch (Exception e) {
            log.error("Error getting Odoo account ID for GL code {}: {}", glCode, e.getMessage());
            return null;
        }
    }

    /**
     * Check if a GL account exists in Odoo by its code. This method validates that the account exists in Odoo's chart
     * of accounts to prevent foreign key constraint violations when creating journal entries.
     *
     * @param glCode
     *            The GL account code to check
     * @return true if the account exists in Odoo, false otherwise
     */
    public boolean doesAccountExistInOdoo(String glCode) {
        if (glCode == null || glCode.trim().isEmpty()) {
            log.warn("Cannot check empty or null GL code in Odoo");
            return false;
        }

        try {
            // Use the existing integration service to get the account ID
            // If it returns a valid ID, the account exists
            Integer accountId = odooIntegrationService.getOdooAccountId(glCode);

            if (accountId != null) {
                log.debug("GL account with code '{}' exists in Odoo with account ID: {}", glCode, accountId);
                return true;
            } else {
                log.debug("GL account with code '{}' does not exist in Odoo", glCode);
                return false;
            }

        } catch (Exception e) {
            log.error("Error checking if GL account '{}' exists in Odoo", glCode, e);
            // Return false on error to be safe - this will prevent posting potentially invalid entries
            return false;
        }
    }

    /**
     * Validate multiple GL account codes exist in Odoo. This is a convenience method for bulk validation.
     *
     * @param glCodes
     *            List of GL codes to validate
     * @return Map of GL code to existence status (true if exists, false if not)
     */
    public Map<String, Boolean> validateMultipleAccountsExistInOdoo(List<String> glCodes) {
        Map<String, Boolean> validationResults = new HashMap<>();

        if (glCodes == null || glCodes.isEmpty()) {
            return validationResults;
        }

        for (String glCode : glCodes) {
            validationResults.put(glCode, doesAccountExistInOdoo(glCode));
        }

        return validationResults;
    }

    /**
     * Enhanced version of postJournalEntriesForLoan with individual entry tracking This method provides granular
     * success/failure tracking for each journal entry
     */
    public EntryProcessingResult postJournalEntriesForLoanWithTracking(Long loanId, List<JournalEntryOdooSync> journalEntryOdooSyncs) {
        List<Long> successfulEntryIds = new ArrayList<>();
        Map<Long, String> failedEntryIds = new HashMap<>();
        Map<Integer, Long> journalToMoveMap = new HashMap<>();
        int movesCreated = 0;

        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                String error = "Odoo authentication failed for loan " + loanId;
                // Mark all entries as failed due to authentication issue
                for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                    failedEntryIds.put(sync.getJournalEntry().getId(), error);
                }
                return new EntryProcessingResult(successfulEntryIds, failedEntryIds, 0, journalToMoveMap);
            }

            List<JournalEntry> journalEntries = journalEntryOdooSyncs.stream().map(JournalEntryOdooSync::getJournalEntry).toList();

            // First pass: validate entries and separate valid from invalid
            List<JournalEntryOdooSync> validEntries = new ArrayList<>();

            for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                JournalEntry entry = sync.getJournalEntry();
                if (!canPostToOdoo(entry)) {
                    String error = String.format("Journal entry %d for loan %d failed validation", entry.getId(), loanId);
                    failedEntryIds.put(entry.getId(), error);
                } else {
                    validEntries.add(sync);
                }
            }

            if (validEntries.isEmpty()) {
                log.warn("No valid journal entries to post for loan {}", loanId);
                return new EntryProcessingResult(successfulEntryIds, failedEntryIds, 0, journalToMoveMap);
            }

            // Group valid entries by journal
            Map<MoveGroupKey, List<JournalEntryOdooSync>> entriesByJournal = new HashMap<>();
            for (JournalEntryOdooSync sync : validEntries) {
                JournalEntry entry = sync.getJournalEntry();
                String glCode = entry.getGlAccount().getGlCode();
                String businessEventType = sync.getBusinessEventType();
                boolean isDebit = entry.isDebitEntry();

                Integer journalId = odooIntegrationService.getJournalIdForGlCode(glCode, businessEventType, isDebit, loanId);
                if (journalId != null) {
                    entriesByJournal.computeIfAbsent(MoveGroupKey.of(journalId, businessEventType), k -> new ArrayList<>()).add(sync);
                } else {
                    String error = String.format("No journal mapping found for GL code %s, business event %s, debit: %s, loanId: %d",
                            glCode, businessEventType, isDebit, loanId);
                    failedEntryIds.put(entry.getId(), error);
                }
            }

            // Process each journal group separately
            for (Map.Entry<MoveGroupKey, List<JournalEntryOdooSync>> journalGroup : entriesByJournal.entrySet()) {
                Integer journalId = journalGroup.getKey().journalId();
                List<JournalEntryOdooSync> groupEntries = journalGroup.getValue();

                try {
                    List<JournalEntry> entries = groupEntries.stream().map(JournalEntryOdooSync::getJournalEntry).toList();
                    String businessEventType = resolveBusinessEventType(groupEntries, entries);

                    // Create the account move for this journal
                    Map<String, Object> moveValues = buildAccountMoveValuesForLoan(loanId, entries, journalId, businessEventType);
                    Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);

                    if (odooMoveId == null) {
                        String error = String.format("Failed to create account move in Odoo for loan %d and journal %d", loanId, journalId);
                        for (JournalEntryOdooSync sync : groupEntries) {
                            failedEntryIds.put(sync.getJournalEntry().getId(), error);
                        }
                        continue;
                    }

                    // Try to post the move
                    Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
                    if (!posted) {
                        log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
                    }

                    // If we get here, the journal group was successful
                    journalToMoveMap.put(journalId, odooMoveId);
                    movesCreated++;
                    for (JournalEntryOdooSync sync : groupEntries) {
                        successfulEntryIds.add(sync.getJournalEntry().getId());
                    }

                    log.info("Successfully posted {} journal entries for loan {} to Odoo journal {} as move {}", groupEntries.size(),
                            loanId, journalId, odooMoveId);

                } catch (Exception e) {
                    // This specific journal group failed
                    String error = String.format("Failed to post journal entries for loan %d, journal %d: %s", loanId, journalId,
                            e.getMessage());
                    log.error("Journal group processing failed for loan {}, journal {}", loanId, journalId, e);

                    for (JournalEntryOdooSync sync : groupEntries) {
                        failedEntryIds.put(sync.getJournalEntry().getId(), error);
                    }
                }
            }

        } catch (Exception e) {
            // Unexpected error during processing
            String error = String.format("Unexpected error during loan %d processing: %s", loanId, e.getMessage());
            log.error("Unexpected error during loan {} processing", loanId, e);

            // Mark any remaining entries that weren't already processed as failed
            for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                Long entryId = sync.getJournalEntry().getId();
                if (!successfulEntryIds.contains(entryId) && !failedEntryIds.containsKey(entryId)) {
                    failedEntryIds.put(entryId, error);
                }
            }
        }

        return new EntryProcessingResult(successfulEntryIds, failedEntryIds, movesCreated, journalToMoveMap);
    }

    /**
     * Enhanced version of postJournalEntriesForBusinessEvent with individual entry tracking
     */
    public EntryProcessingResult postJournalEntriesForBusinessEventWithTracking(String businessEventType,
            List<JournalEntryOdooSync> journalEntryOdooSyncs) {
        List<Long> successfulEntryIds = new ArrayList<>();
        Map<Long, String> failedEntryIds = new HashMap<>();
        Map<Integer, Long> journalToMoveMap = new HashMap<>();

        try {
            // Authenticate with Odoo
            Integer uid = odooApiClient.authenticate();
            if (uid == null) {
                String error = "Odoo authentication failed for business event " + businessEventType;
                for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                    failedEntryIds.put(sync.getJournalEntry().getId(), error);
                }
                return new EntryProcessingResult(successfulEntryIds, failedEntryIds, 0, journalToMoveMap);
            }

            List<JournalEntry> journalEntries = journalEntryOdooSyncs.stream().map(JournalEntryOdooSync::getJournalEntry).toList();

            // Validate entries and separate valid from invalid
            List<JournalEntryOdooSync> validEntries = new ArrayList<>();

            for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                JournalEntry entry = sync.getJournalEntry();
                if (!canPostToOdoo(entry)) {
                    String error = String.format("Journal entry %d for business event %s failed validation", entry.getId(),
                            businessEventType);
                    failedEntryIds.put(entry.getId(), error);
                } else {
                    validEntries.add(sync);
                }
            }

            if (validEntries.isEmpty()) {
                log.warn("No valid journal entries to post for business event {}", businessEventType);
                return new EntryProcessingResult(successfulEntryIds, failedEntryIds, 0, journalToMoveMap);
            }

            // Group valid entries by journal
            Map<Integer, List<JournalEntryOdooSync>> entriesByJournal = new HashMap<>();
            for (JournalEntryOdooSync sync : validEntries) {
                JournalEntry entry = sync.getJournalEntry();
                String glCode = entry.getGlAccount().getGlCode();
                boolean isDebit = entry.isDebitEntry();

                // For business event processing, loanId may be available from the sync record
                Long entryLoanId = sync.getLoanId();
                Integer journalId = odooIntegrationService.getJournalIdForGlCode(glCode, sync.getBusinessEventType(), isDebit, entryLoanId);
                if (journalId != null) {
                    entriesByJournal.computeIfAbsent(journalId, k -> new ArrayList<>()).add(sync);
                } else {
                    String error = String.format("No journal mapping found for GL code %s, business event %s, debit: %s", glCode,
                            businessEventType, isDebit);
                    failedEntryIds.put(entry.getId(), error);
                }
            }

            // Process each journal group separately
            for (Map.Entry<Integer, List<JournalEntryOdooSync>> journalGroup : entriesByJournal.entrySet()) {
                Integer journalId = journalGroup.getKey();
                List<JournalEntryOdooSync> groupEntries = journalGroup.getValue();

                try {
                    List<JournalEntry> entries = groupEntries.stream().map(JournalEntryOdooSync::getJournalEntry).toList();

                    // Create the account move for this journal
                    Map<String, Object> moveValues = buildAccountMoveValuesForBusinessEvent(businessEventType, entries, journalId);
                    Long odooMoveId = odooApiClient.create(uid, "account.move", moveValues);

                    if (odooMoveId == null) {
                        String error = String.format("Failed to create account move in Odoo for business event %s and journal %d",
                                businessEventType, journalId);
                        for (JournalEntryOdooSync sync : groupEntries) {
                            failedEntryIds.put(sync.getJournalEntry().getId(), error);
                        }
                        continue;
                    }

                    // Try to post the move
                    Boolean posted = odooApiClient.postAccountMove(uid, odooMoveId);
                    if (!posted) {
                        log.warn("Created move {} in Odoo but failed to post it - move remains in draft state", odooMoveId);
                    }

                    // If we get here, the journal group was successful
                    journalToMoveMap.put(journalId, odooMoveId);
                    for (JournalEntryOdooSync sync : groupEntries) {
                        successfulEntryIds.add(sync.getJournalEntry().getId());
                    }

                    log.info("Successfully posted {} journal entries for business event {} to Odoo journal {} as move {}",
                            groupEntries.size(), businessEventType, journalId, odooMoveId);

                } catch (Exception e) {
                    // This specific journal group failed
                    String error = String.format("Failed to post journal entries for business event %s, journal %d: %s", businessEventType,
                            journalId, e.getMessage());
                    log.error("Journal group processing failed for business event {}, journal {}", businessEventType, journalId, e);

                    for (JournalEntryOdooSync sync : groupEntries) {
                        failedEntryIds.put(sync.getJournalEntry().getId(), error);
                    }
                }
            }

        } catch (Exception e) {
            // Unexpected error during processing
            String error = String.format("Unexpected error during business event %s processing: %s", businessEventType, e.getMessage());
            log.error("Unexpected error during business event {} processing", businessEventType, e);

            // Mark any remaining entries that weren't already processed as failed
            for (JournalEntryOdooSync sync : journalEntryOdooSyncs) {
                Long entryId = sync.getJournalEntry().getId();
                if (!successfulEntryIds.contains(entryId) && !failedEntryIds.containsKey(entryId)) {
                    failedEntryIds.put(entryId, error);
                }
            }
        }

        return new EntryProcessingResult(successfulEntryIds, failedEntryIds, journalToMoveMap.size(), journalToMoveMap);
    }

}
