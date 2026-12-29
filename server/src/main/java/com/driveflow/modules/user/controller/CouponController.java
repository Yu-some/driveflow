package com.driveflow.modules.user.controller;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.CouponWalletService;
import com.driveflow.modules.user.service.CouponWalletService.CouponView;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** C5 用户券包：仅角色 USER 的本人账号；A 的订单占用/核销/返还通过 CouponWalletService 在同一事务内调用。 */
@RestController
@RequestMapping("/api/v1")
public class CouponController {
    private final CouponWalletService coupons;

    public CouponController(CouponWalletService coupons) {
        this.coupons = coupons;
    }

    @GetMapping("/me/coupons")
    public ApiResponse<List<CouponView>> myCoupons(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(coupons.myCoupons(actor));
    }

    @PostMapping("/me/coupons/{code}/claim")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CouponView> claim(@AuthenticationPrincipal UserView actor, @PathVariable String code) {
        return ApiResponse.ok(coupons.claim(actor, code));
    }
}
