package com.driveflow.modules.order;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;

import static com.driveflow.modules.order.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderRulesTest {
    @Test
    void onlyDocumentedTransitionsAreAllowed() {
        var expected = java.util.Map.of(
                PENDING, java.util.Set.of(APPROVED, REJECTED, CANCELLED, EXPIRED),
                APPROVED, java.util.Set.of(RENTING, CANCELLED, EXPIRED),
                RENTING, java.util.Set.of(RETURNED), RETURNED, java.util.Set.of(SETTLED));
        for (var from : values()) for (var to : values()) {
            if (expected.getOrDefault(from, java.util.Set.of()).contains(to)) from.requireNext(to);
            else assertThrows(ResponseStatusException.class, () -> from.requireNext(to));
        }
    }

    @Test
    void shanghaiMidnightAndNinetyDays() {
        var calendar = new Availability(null, Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"), ZoneOffset.UTC));
        var today = LocalDate.parse("2027-01-01");
        assertEquals(today, calendar.today());
        calendar.validate(today, today.plusDays(90));
        for (int days : new int[]{-1, 0, 91})
            assertThrows(ResponseStatusException.class, () -> calendar.validate(today, today.plusDays(days)));
        assertThrows(ResponseStatusException.class, () -> calendar.validate(today.minusDays(1), today));
    }
}
