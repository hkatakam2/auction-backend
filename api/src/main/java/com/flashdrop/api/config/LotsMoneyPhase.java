package com.flashdrop.api.config;

import java.util.Locale;

/**
 * Runtime migration phases for splitting {@code lots.starting_price_cents}
 * into {@code starting_amount_cents} and {@code currency_code}.
 */
public enum LotsMoneyPhase {
    LEGACY,
    DUAL_WRITE,
    NEW_ONLY;

    public static LotsMoneyPhase fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("lots-money-phase must not be blank");
        }
        return LotsMoneyPhase.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }
}
