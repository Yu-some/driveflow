package com.driveflow.modules.order;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 分时出车窗口：约定取车前 2 小时开始，最晚到约定取车后 2 小时或约定归还（取较早者）。 */
class AvailabilityPickupWindowTest {
    private static final Instant START = Instant.parse("2026-12-31T02:00:00Z");
    private static final Instant END = START.plus(Duration.ofHours(5));

    @Test
    void pickupWindowOpensTwoHoursEarlyAndStaysOpenTwoHoursAfterStart() {
        assertFalse(Availability.withinPickupWindow(START, END, START.minus(Duration.ofHours(2)).minusNanos(1)));
        assertTrue(Availability.withinPickupWindow(START, END, START.minus(Duration.ofHours(2))));
        assertTrue(Availability.withinPickupWindow(START, END, START));
        assertTrue(Availability.withinPickupWindow(START, END, START.plus(Duration.ofHours(2)).minusNanos(1)));
        assertFalse(Availability.withinPickupWindow(START, END, START.plus(Duration.ofHours(2))));
    }

    @Test
    void pickupDeadlineNeverExceedsReturnTimeForShortRental() {
        Instant end = START.plus(Duration.ofMinutes(90));
        assertTrue(Availability.withinPickupWindow(START, end, end.minusNanos(1)));
        assertFalse(Availability.withinPickupWindow(START, end, end));
    }
}
