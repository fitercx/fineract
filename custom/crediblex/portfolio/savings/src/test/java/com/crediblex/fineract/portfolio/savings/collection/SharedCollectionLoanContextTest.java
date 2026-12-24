package com.crediblex.fineract.portfolio.savings.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SharedCollectionLoanContextTest {

    @Test
    void nestedCallsRestoreTheOuterLoan() {
        SharedCollectionLoanContext.runForLoan(1L, () -> {
            assertThat(SharedCollectionLoanContext.<Long>callForLoan(null, SharedCollectionLoanContext::currentLoanId)).isNull();
            assertThat(SharedCollectionLoanContext.<Long>callForLoan(2L, SharedCollectionLoanContext::currentLoanId)).isEqualTo(2L);
            assertThat(SharedCollectionLoanContext.currentLoanId()).isEqualTo(1L);
        });
        assertThat(SharedCollectionLoanContext.currentLoanId()).isNull();
    }

    @Test
    void loanDoesNotLeakAfterAFailure() {
        assertThatThrownBy(() -> SharedCollectionLoanContext.runForLoan(1L, () -> {
            throw new IllegalStateException("failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(SharedCollectionLoanContext.currentLoanId()).isNull();
    }
}
