package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

final class MoneyTest {
    @Test
    void parsesPlainAmountsAndThousandsSeparators() {
        assertEquals(new BigDecimal("1500"), Money.parse("1,500"));
        assertEquals(new BigDecimal("1000.25"), Money.parse("1,000.25"));
        assertEquals(new BigDecimal("1500"), Money.parse("1500"));
        assertEquals(new BigDecimal("-25.50"), Money.parse("-25.50"));
    }

    @Test
    void parsesMagnitudeSuffixesCaseInsensitively() {
        assertEquals(new BigDecimal("1500.0"), Money.parse("1.5k"));
        assertEquals(new BigDecimal("2000000"), Money.parse("2m"));
        assertEquals(new BigDecimal("3000000000"), Money.parse("3B"));
        assertEquals(new BigDecimal("4000000000000"), Money.parse("4t"));
    }

    @Test
    void rejectsMalformedAndExcessivelyLargeAmounts() {
        assertNull(Money.parse(null));
        assertNull(Money.parse(""));
        assertNull(Money.parse(" "));
        assertNull(Money.parse("abc"));
        assertNull(Money.parse("1.2.3"));
        assertNull(Money.parse("1,2,3"));
        assertNull(Money.parse("12,34"));
        assertNull(Money.parse("1234,567"));
        assertNull(Money.parse("1234567890123456789012345"));
    }

    @Test
    void roundsInputToEightFractionalDigits() {
        assertEquals(new BigDecimal("0.12345679"), Money.parse("0.123456789"));
    }

    @Test
    void computesPercentagesWithDeterministicScale() {
        assertEquals(0, Money.pct(new BigDecimal("100"), new BigDecimal("2.5"))
                .compareTo(new BigDecimal("2.500000000000")));
    }

    @Test
    void formatsCompactValuesWithoutLocaleDependentSeparators() {
        assertEquals("1.50K", Money.compact(new BigDecimal("1500")));
        assertEquals("2.00M", Money.compact(new BigDecimal("2000000")));
        assertEquals("-3.00", Money.compact(new BigDecimal("-3")));
    }
}
