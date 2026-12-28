package com.driveflow.modules.vehicle;

import com.driveflow.modules.vehicle.VehicleData.Status;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;

/** 运营状态迁移规则。在售车仍有待取车或在租订单时不得下架或转维保。 */
public final class VehicleStatusRules {
    private VehicleStatusRules() {}

    public static boolean changed(Status from, Status to) {
        return from != to;
    }

    public static void requireLeavable(Status from, Status to, boolean hasActiveOrders) {
        if (from == Status.LISTED && to != Status.LISTED && hasActiveOrders) {
            throw new ResponseStatusException(CONFLICT, "VEHICLE_BUSY");
        }
    }
}
