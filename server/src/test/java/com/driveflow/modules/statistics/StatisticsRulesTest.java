package com.driveflow.modules.statistics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StatisticsRulesTest {

    @Test
    void utilizationIsRatioOrNullWhenNoOperableDays() {
        assertEquals(0.5000, StatisticsService.utilization(7, 14).doubleValue(), 1e-9);
        assertNull(StatisticsService.utilization(3, 0));
    }
}
