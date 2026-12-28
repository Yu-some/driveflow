package com.driveflow.modules.order;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Instant;
import java.util.List;

public final class OrderData {
    private OrderData() {}

    public record Dates(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                        @NotNull LocalDate startDate, @NotNull LocalDate endDate, Long pickupStoreId, Long returnStoreId) {
        public Dates(String id, LocalDate start, LocalDate end) { this(id, start, end, null, null); }
    }
    public record Booking(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                          @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                          @NotBlank String quoteFingerprint, Long pickupStoreId, Long returnStoreId) {
        public Booking(String id, LocalDate start, LocalDate end, String fingerprint) {
            this(id, start, end, fingerprint, null, null);
        }
    }
    public record Appointment(long id, long storeId, LocalDate appointmentDate, int startHour,
                              boolean abnormal, String note, String fee, String status, String reason) {}
    public record Cancellation(@NotBlank String reason) {}
    public enum Decision { APPROVE, REJECT }
    public record Review(@NotNull Decision decision, String reason) {}
    public record Page<T>(List<T> items, int page, int size, long total) {}
    public record Settlement(String receiptNo, Instant paidAt, String paidAmount) {}
    public record Receipt(String kind, Instant occurredAt, int mileageKm, String condition, List<String> photoIds) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Order(String id, String orderNo, String vehicleId, String model, LocalDate startDate,
                        LocalDate endDate, OrderStatus status, String total, Quote quote, String overdueAmount,
                        String paidAmount, Settlement settlement, List<Receipt> receipts, String reason,
                        long pickupStoreId, long returnStoreId, String relocationFee, Appointment appointment)
            implements IdempotencyService.Resource {
        public String resourceId() { return id; }
    }

    public record Row(long id, String orderNo, long userId, long vehicleId, LocalDate startDate, LocalDate endDate,
                      OrderStatus status, String processId, String model, BigDecimal rentAmount,
                      BigDecimal overdueAmount, String quoteSnapshot, long pickupStoreId, long returnStoreId, BigDecimal relocationFee) {}
}
