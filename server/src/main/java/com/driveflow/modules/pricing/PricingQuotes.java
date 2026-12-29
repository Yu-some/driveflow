package com.driveflow.modules.pricing;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * B 自己的试算入口，支持选择保障方案。
 * A 的 POST /quotes 暂时只接自然日与路线参数，等他按协作约定透传方案编号后可以合并到同一响应。
 */
@RestController
@RequestMapping("/api/v1/pricing")
public class PricingQuotes {
    public record Preview(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                          @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                          Long pickupStoreId, Long returnStoreId, Long protectionPlanId) {}

    private final BookingPricing pricing;
    private final Availability availability;

    public PricingQuotes(BookingPricing pricing, Availability availability) {
        this.pricing = pricing;
        this.availability = availability;
    }

    @PostMapping("/quotes")
    @Transactional
    public ApiResponse<BookingPricing.Quote> quote(@Valid @RequestBody Preview input) {
        availability.validate(input.startDate(), input.endDate());
        var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
        return ApiResponse.ok(pricing.route(vehicle, input.startDate(), input.endDate(),
                input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId()).quote());
    }
}
