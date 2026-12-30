package com.driveflow.modules.settlement;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.settlement.PaymentData.Ledger;
import com.driveflow.modules.settlement.PaymentData.Pay;
import com.driveflow.modules.settlement.PaymentData.PaymentSession;
import com.driveflow.modules.settlement.PaymentData.SessionInput;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** T18 模拟收银台：本人付款与查账，总部或有权门店重试退款、解冻流水。 */
@RestController
@RequestMapping("/api/v1")
public class Payments {
    private final PaymentService payments;

    public Payments(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping("/orders/{id}/payments")
    public ApiResponse<Ledger> pay(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                   @Valid @RequestBody Pay input) {
        if (input.kind() != null && "INITIAL".equalsIgnoreCase(input.kind().strip()) && input.orderVersion() == null) {
            throw new ResponseStatusException(BAD_REQUEST, "ORDER_VERSION_REQUIRED");
        }
        return ApiResponse.ok(payments.pay(actor, id, input));
    }

    @PostMapping("/orders/{id}/payment-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<PaymentSession> createSession(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                     @RequestBody SessionInput input) {
        return ApiResponse.ok(payments.createSession(actor, id, input));
    }

    @GetMapping({"/orders/{id}/ledger", "/admin/orders/{id}/ledger"})
    public ApiResponse<Ledger> ledger(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        return ApiResponse.ok(payments.ledger(actor, id));
    }

    @PostMapping("/admin/orders/{id}/ledger/{entryId}/retry")
    public ApiResponse<Ledger> retry(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                     @PathVariable long entryId, @RequestHeader("Idempotency-Key") UUID key) {
        return ApiResponse.ok(payments.retry(actor, id, entryId, key));
    }
}
