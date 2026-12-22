package dev.bullvane.oms.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Conversions between the API's decimal rupee strings and the integers used everywhere else.
 * Money is paise, prices are ticks of Rs 0.05 (5 paise). No floating point anywhere.
 */
public final class Money {

    public static final long PAISE_PER_TICK = 5;
    public static final String INR = "INR";

    private Money() {
    }

    /** "1555.05" -> 31101 ticks. Throws if the price is not a whole number of ticks. */
    public static long rupeesToTicks(BigDecimal rupees) {
        BigDecimal paise = rupees.movePointRight(2);
        if (paise.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("price has more than two decimals");
        }
        long p = paise.longValueExact();
        if (p % PAISE_PER_TICK != 0) {
            throw new IllegalArgumentException("price must be a multiple of 0.05");
        }
        return p / PAISE_PER_TICK;
    }

    public static String ticksToRupees(long ticks) {
        return paiseToRupees(ticks * PAISE_PER_TICK);
    }

    public static String paiseToRupees(long paise) {
        return BigDecimal.valueOf(paise, 2).toPlainString();
    }

    /** Value of {@code qty} shares at {@code priceTicks}, in paise. */
    public static long notional(long priceTicks, long qty) {
        return Math.multiplyExact(Math.multiplyExact(priceTicks, PAISE_PER_TICK), qty);
    }

    /**
     * Fee in paise, rounded down. Rounding down matters: the sum of fees on partial fills can then
     * never exceed the fee on the whole order, so a buy reservation of notional + fee always covers it.
     */
    public static long fee(long notionalPaise, int bps) {
        return Math.multiplyExact(notionalPaise, bps) / 10_000;
    }

    /** Average price of a fill set, to the paisa. */
    public static String averagePrice(long notionalPaise, long qty) {
        if (qty == 0) {
            return null;
        }
        return BigDecimal.valueOf(notionalPaise).divide(BigDecimal.valueOf(qty * 100L), 2, RoundingMode.HALF_UP).toPlainString();
    }
}
