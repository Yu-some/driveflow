package com.driveflow.modules.vehicle;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/** M02 车辆后台的入参与返回。用户选车不返回车牌。 */
public final class VehicleData {
    private VehicleData() {}

    public enum Status { DRAFT, LISTED, MAINTENANCE, OFFLINE }

    public record Input(
            @NotBlank @Size(max = 16) String plateNo,
            @NotBlank @Size(max = 50) String brand,
            @NotBlank @Size(max = 60) String model,
            @NotBlank @Size(max = 24) String category,
            @NotNull @Min(1) @Max(9) Integer seats,
            @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal dailyPrice,
            @NotNull List<@NotBlank String> imageIds,
            @NotNull Status status, Long storeId) {}

    public record Patch(
            @Size(max = 16) String plateNo,
            @Size(max = 50) String brand,
            @Size(max = 60) String model,
            @Size(max = 24) String category,
            @Min(1) @Max(9) Integer seats,
            @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal dailyPrice,
            List<@NotBlank String> imageIds,
            Status status) {
        public boolean empty() {
            return plateNo == null && brand == null && model == null && category == null
                    && seats == null && dailyPrice == null && imageIds == null && status == null;
        }
    }

    public record AdminVehicle(String id, String plateNo, String brand, String model, String category,
                               int seats, String dailyPrice, String status, long homeStoreId, long currentStoreId, List<String> imageIds) {}
}
