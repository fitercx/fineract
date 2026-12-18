package com.crediblex.fineract.accounting.journalentry.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.crediblex.fineract.accounting.journalentry.journalentry.CustomLoanDTO;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.accounting.common.AccountingConstants.AccrualAccountsForLoan;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.loanaccount.data.LoanTransactionEnumData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FactorRatePenaltyAccrualAdjustmentTest {

    private static final Long LOAN_ID = 14669L;
    private static final Long PRODUCT_ID = 4L;
    private static final Long OFFICE_ID = 1L;
    private static final Long PAYMENT_TYPE_ID = 1L;
    private static final String CURRENCY = "AED";
    private static final String TRANSACTION_ID = "99";
    private static final LocalDate TRANSACTION_DATE = LocalDate.of(2026, 12, 1);
    private static final BigDecimal PENALTY = new BigDecimal("25.40");

    private AccountingProcessorHelper helper;
    private LOCAccountingHelper locAccountingHelper;
    private CustomAccrualBasedAccountingProcessorForLoan processor;
    private Office office;
    private GLAccount feeIncome;

    @BeforeEach
    void setUp() throws Exception {
        helper = mock(AccountingProcessorHelper.class);
        locAccountingHelper = mock(LOCAccountingHelper.class);
        processor = new CustomAccrualBasedAccountingProcessorForLoan(helper, mock(JournalEntryWritePlatformService.class));
        Field field = CustomAccrualBasedAccountingProcessorForLoan.class.getDeclaredField("locAccountingHelper");
        field.setAccessible(true);
        field.set(processor, locAccountingHelper);
        office = mock(Office.class);
        feeIncome = mock(GLAccount.class);
        when(locAccountingHelper.getFactorRateFeeIncomeGLAccount()).thenReturn(feeIncome);
    }

    @Test
    void penaltyAdjustmentDebitsProcessingFeeIncomeAndCreditsPenaltiesReceivable() {
        processor.createJournalEntriesForAccruals(factorRateLoan(adjustment(PENALTY)), adjustment(PENALTY), office);

        verify(helper).createDebitJournalEntryForLoan(office, CURRENCY, LOAN_ID, TRANSACTION_ID, TRANSACTION_DATE, PENALTY, feeIncome);
        verify(helper).createCreditJournalEntryForLoan(office, CURRENCY, AccrualAccountsForLoan.PENALTIES_RECEIVABLE.getValue(), PRODUCT_ID,
                PAYMENT_TYPE_ID, LOAN_ID, TRANSACTION_ID, TRANSACTION_DATE, PENALTY);
        verify(helper, never()).createJournalEntriesForLoanCharges(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingProcessingFeeIncomePostsNoPenaltyJournals() {
        when(locAccountingHelper.getFactorRateFeeIncomeGLAccount()).thenReturn(null);

        processor.createJournalEntriesForAccruals(factorRateLoan(adjustment(PENALTY)), adjustment(PENALTY), office);

        verify(helper, never()).createDebitJournalEntryForLoan(any(), any(), any(), any(), any(), any(), any(GLAccount.class));
        verify(helper, never()).createJournalEntriesForLoanCharges(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static LoanTransactionDTO adjustment(final BigDecimal penalties) {
        LoanTransactionEnumData type = mock(LoanTransactionEnumData.class);
        when(type.isAccrualAdjustment()).thenReturn(true);
        LoanTransactionDTO transaction = mock(LoanTransactionDTO.class);
        when(transaction.getTransactionType()).thenReturn(type);
        when(transaction.getTransactionId()).thenReturn(TRANSACTION_ID);
        when(transaction.getTransactionDate()).thenReturn(TRANSACTION_DATE);
        when(transaction.getPenalties()).thenReturn(penalties);
        when(transaction.getInterest()).thenReturn(BigDecimal.ZERO);
        when(transaction.getFees()).thenReturn(BigDecimal.ZERO);
        when(transaction.getPaymentTypeId()).thenReturn(PAYMENT_TYPE_ID);
        return transaction;
    }

    private static CustomLoanDTO factorRateLoan(final LoanTransactionDTO transaction) {
        CustomLoanDTO loan = new CustomLoanDTO(LOAN_ID, PRODUCT_ID, OFFICE_ID, CURRENCY, false, false, true, List.of(transaction), false,
                false, null, null);
        loan.setFactorRateEnabled(true);
        return loan;
    }
}
