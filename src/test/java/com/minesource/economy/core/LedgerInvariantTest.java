package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

final class LedgerInvariantTest {
    @Test
    void combinedFeesNeverExceedGrossAndTaxHasPriority() {
        Ledger.Fees fees = Ledger.capFees(
                new BigDecimal("100.00"),
                new BigDecimal("25.00"),
                new BigDecimal("90.00"));
        assertEquals(0, fees.fee().compareTo(new BigDecimal("10.00")));
        assertEquals(0, fees.tax().compareTo(new BigDecimal("90.00")));
        assertEquals(0, fees.net().compareTo(BigDecimal.ZERO));
        assertEquals(0, fees.fee().add(fees.tax()).add(fees.net()).compareTo(new BigDecimal("100.00")));
    }

    @Test
    void normalFeesPreserveGrossConservation() {
        Ledger.Fees fees = Ledger.capFees(
                new BigDecimal("250.00"),
                new BigDecimal("5.00"),
                new BigDecimal("12.50"));
        assertEquals(0, fees.fee().compareTo(new BigDecimal("5.00")));
        assertEquals(0, fees.tax().compareTo(new BigDecimal("12.50")));
        assertEquals(0, fees.net().compareTo(new BigDecimal("232.50")));
        assertEquals(0, fees.fee().add(fees.tax()).add(fees.net()).compareTo(new BigDecimal("250.00")));
    }

    @Test
    void invalidFeeInputsAreRejected() {
        assertThrows(EcoException.class, () -> Ledger.capFees(
                new BigDecimal("10"), new BigDecimal("-1"), BigDecimal.ZERO));
        assertThrows(EcoException.class, () -> Ledger.capFees(
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
    }
}
