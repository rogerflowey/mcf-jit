package com.mcfjit.runtime;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * Shared Minecraft macro floating-point formatter with an IEEE-754 exact-integer fast path
 * and bounded 15-fraction-digit {@link DecimalFormat} fallback matching Vanilla's
 * {@code MacroFunction} number stringification (shared across MC 1.21.x and 26.x).
 */
public final class MacroFormatUtil {

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    private MacroFormatUtil() {}

    public static String formatMacroDouble(double d) {
        if (d >= -9007199254740992.0 && d <= 9007199254740992.0) {
            long lv = (long) d;
            if ((double) lv == d) {
                if (lv == 0L) {
                    return Double.doubleToRawLongBits(d) < 0L ? "-0" : "0";
                }
                if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                    return Integer.toString((int) lv);
                }
                return Long.toString(lv);
            }
        }
        return TL_DECIMAL_FORMAT.get().format(d);
    }

    /** Clears the calling thread's cached {@link DecimalFormat} instance (called on server stop/reload). */
    public static void clearThreadLocals() {
        TL_DECIMAL_FORMAT.remove();
    }
}
