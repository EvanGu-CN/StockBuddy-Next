package com.stockbuddy.core.company.domain;

/**
 * Block-level status for the price-reference view (design doc §7.4 uses the literal
 * lowercase values {@code invalid} / {@code missing}).
 *
 * <p>Each of the three blocks reports its own status — one block never stands in for
 * another, and a degraded block always carries a reason.
 */
public final class BlockStatus {

    public static final String OK = "ok";
    public static final String MISSING = "missing";
    public static final String INVALID = "invalid";
    public static final String DOWN = "down";

    private BlockStatus() {
    }
}
