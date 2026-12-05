package com.ledgerflow.common;

/** Amounts are integer paise. Responses carry them as strings so JavaScript cannot lose precision. */
public final class Money {
    /** Per-operation ceiling: 10^12 paise. */
    public static final long MAX = 1_000_000_000_000L;

    private Money() {}

    public static String str(long minor) {
        return Long.toString(minor);
    }
}
