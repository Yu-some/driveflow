package com.driveflow.modules.vehicle;

import com.driveflow.modules.vehicle.VehicleData.Status;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static com.driveflow.modules.vehicle.VehicleData.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class VehicleStatusRulesTest {
    @Test
    void listedVehicleWithActiveOrdersCannotLeaveListing() {
        for (Status next : List.of(MAINTENANCE, OFFLINE, DRAFT)) {
            var blocked = assertThrows(ResponseStatusException.class,
                    () -> VehicleStatusRules.requireLeavable(LISTED, next, true));
            assertEquals(409, blocked.getStatusCode().value());
            assertEquals("VEHICLE_BUSY", blocked.getReason());
        }
    }

    @Test
    void idleVehicleAndRegistrationsAreAllowed() {
        assertDoesNotThrow(() -> VehicleStatusRules.requireLeavable(LISTED, MAINTENANCE, false));
        assertDoesNotThrow(() -> VehicleStatusRules.requireLeavable(LISTED, OFFLINE, false));
        assertDoesNotThrow(() -> VehicleStatusRules.requireLeavable(MAINTENANCE, LISTED, true));
        assertDoesNotThrow(() -> VehicleStatusRules.requireLeavable(DRAFT, LISTED, true));
        assertDoesNotThrow(() -> VehicleStatusRules.requireLeavable(LISTED, LISTED, true));
    }

    @Test
    void historyOnlyAdvancesWhenStatusActuallyChanges() {
        assertTrue(VehicleStatusRules.changed(LISTED, MAINTENANCE));
        assertTrue(VehicleStatusRules.changed(OFFLINE, LISTED));
        assertFalse(VehicleStatusRules.changed(LISTED, LISTED));
    }
}
