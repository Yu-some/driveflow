package com.driveflow.modules.user.controller;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.PageResult;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.MemberService;
import com.driveflow.modules.user.service.MemberService.FavoriteView;
import com.driveflow.modules.user.service.MemberService.Points;
import com.driveflow.modules.user.service.MemberService.ReviewInput;
import com.driveflow.modules.user.service.MemberService.ReviewView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class MemberController {
    private final MemberService members;
    public MemberController(MemberService members) { this.members = members; }

    @GetMapping("/me/favorites")
    public ApiResponse<List<FavoriteView>> favorites(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(members.favorites(actor));
    }
    @PutMapping("/me/favorites/{vehicleId}")
    public ApiResponse<?> favorite(@AuthenticationPrincipal UserView actor, @PathVariable long vehicleId) {
        members.favorite(actor, vehicleId); return ApiResponse.ok(vehicleId);
    }
    @DeleteMapping("/me/favorites/{vehicleId}")
    public ApiResponse<?> unfavorite(@AuthenticationPrincipal UserView actor, @PathVariable long vehicleId) {
        members.unfavorite(actor, vehicleId); return ApiResponse.ok(vehicleId);
    }
    @PostMapping("/orders/{id}/review")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ReviewView> review(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                          @Valid @RequestBody ReviewInput input) {
        return ApiResponse.ok(members.review(actor, id, input));
    }
    @GetMapping("/vehicles/{id}/reviews")
    public ApiResponse<PageResult<ReviewView>> reviews(@PathVariable long id,
            @RequestParam(defaultValue = "1") @Min(1) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ApiResponse.ok(members.vehicleReviews(id, page, size));
    }
    @GetMapping("/me/points")
    public ApiResponse<Points> points(@AuthenticationPrincipal UserView actor) { return ApiResponse.ok(members.points(actor)); }

    @GetMapping("/me/reviews")
    public ApiResponse<List<ReviewView>> myReviews(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(members.myReviews(actor));
    }
}
