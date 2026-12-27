package com.driveflow.modules.order;

import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;

public enum OrderStatus {
    PENDING, APPROVED, REJECTED, CANCELLED, EXPIRED, RENTING, RETURNED, SETTLED;

    public void requireNext(OrderStatus next) {
        boolean allowed = switch (this) {
            case PENDING -> next == APPROVED || next == REJECTED || next == CANCELLED || next == EXPIRED;
            case APPROVED -> next == RENTING || next == CANCELLED || next == EXPIRED;
            case RENTING -> next == RETURNED;
            case RETURNED -> next == SETTLED;
            default -> false;
        };
        if (!allowed) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
    }
}
