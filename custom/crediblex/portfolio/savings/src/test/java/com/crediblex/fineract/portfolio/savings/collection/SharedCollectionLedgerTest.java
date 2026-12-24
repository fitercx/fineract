package com.crediblex.fineract.portfolio.savings.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class SharedCollectionLedgerTest {

    private static final Long SAVINGS = 10L;
    private static final Long LOAN = 20L;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private SharedCollectionLedger ledger;

    @Test
    void loanOnItsOwnAccountMaySpendTheWholeBalance() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(SAVINGS))).thenReturn(0);
        assertThat(ledger.spendableForLoan(SAVINGS, LOAN, new BigDecimal("100"))).isEqualByComparingTo("100");
    }

    @Test
    void loanOnSharedAccountMaySpendOnlyItsReserve() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(SAVINGS))).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), eq(BigDecimal.class), eq(SAVINGS), eq(LOAN))).thenReturn(new BigDecimal("60"));
        assertThat(ledger.spendableForLoan(SAVINGS, LOAN, new BigDecimal("100"))).isEqualByComparingTo("60");
    }

    @Test
    void overdrawnReserveIsRejected() {
        when(jdbcTemplate.queryForList(contains("PARTITION BY loan_id"), eq(Long.class), eq(SAVINGS))).thenReturn(List.of(LOAN));
        assertThatThrownBy(() -> ledger.assertCovered(SAVINGS)).isInstanceOf(GeneralPlatformDomainRuleException.class)
                .hasMessageContaining("reserved for loan(s) [20]");
    }

    @Test
    void overdrawnUnallocatedMoneyIsRejected() {
        stubUnallocated("-0.01");
        assertThatThrownBy(() -> ledger.assertCovered(SAVINGS)).isInstanceOf(GeneralPlatformDomainRuleException.class)
                .hasMessageContaining("Not enough unallocated money");
    }

    @Test
    void coveredAccountPasses() {
        stubUnallocated("0");
        assertThatCode(() -> ledger.assertCovered(SAVINGS)).doesNotThrowAnyException();
    }

    private void stubUnallocated(final String lowest) {
        lenient().when(jdbcTemplate.queryForList(anyString(), eq(Long.class), eq(SAVINGS))).thenReturn(List.of());
        when(jdbcTemplate.queryForObject(anyString(), eq(BigDecimal.class), eq(SAVINGS), eq(SAVINGS))).thenReturn(new BigDecimal(lowest));
    }
}
