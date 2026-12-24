package com.crediblex.fineract.portfolio.savings.collection;

import java.util.function.Supplier;

/**
 * Names the loan a savings movement is for while it runs. On a shared collection account the guard, the accounting
 * processors and the Odoo tracking all need the loan before {@code associated_loan_id} is written, so it travels on the
 * thread. No loan means the money is unallocated.
 */
public final class SharedCollectionLoanContext {

    private static final ThreadLocal<Long> LOAN_ID = new ThreadLocal<>();

    private SharedCollectionLoanContext() {}

    public static Long currentLoanId() {
        return LOAN_ID.get();
    }

    public static <T> T callForLoan(final Long loanId, final Supplier<T> action) {
        final Long previous = LOAN_ID.get();
        set(loanId);
        try {
            return action.get();
        } finally {
            set(previous);
        }
    }

    public static void runForLoan(final Long loanId, final Runnable action) {
        callForLoan(loanId, () -> {
            action.run();
            return null;
        });
    }

    private static void set(final Long loanId) {
        if (loanId == null) {
            LOAN_ID.remove();
        } else {
            LOAN_ID.set(loanId);
        }
    }
}
