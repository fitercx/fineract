package com.crediblex.fineract.accounting.journalentry.service;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Savings-side events of an Invoice Financing LOC and the GL pair finance books for each of them.
 */
@Getter
@RequiredArgsConstructor
public enum InvoiceFinancingSavingsEvent {

    /** Client Receivable Clearing / LP Investor Loan - Margin Liability. */
    CASH_MARGIN_RECEIVED("100062", "210002"), //
    CASH_MARGIN_RETURNED("210002", "100062"), //
    /** Client Receivable Clearing / LOC - Clearing Account. */
    DEPOSIT("100062", "200080"), //
    REFUND("200080", "100062"), //
    /** Loan Payable - Invoice Discounting / Credible X Limited LOAN DISB. A/C. */
    PAYOUT("200041", "100003");

    private final String debitGlCode;
    private final String creditGlCode;
}
