package dev.bullvane.marketdata;

import java.math.BigDecimal;

/** Ticks of Rs 0.05 to decimal strings: exact, and what exchanges send so clients never see float noise. */
final class Prices {

    private Prices() {
    }

    static String rupees(long ticks) {
        return BigDecimal.valueOf(ticks * 5, 2).toPlainString();
    }
}
