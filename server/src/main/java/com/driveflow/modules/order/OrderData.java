package com.driveflow.modules.order;

import com.driveflow.common.IdempotencyService;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class OrderData {
    private OrderData() {}

    /**
     * 新单二选一：自然日（startDate/endDate）或时分（startAt/endAt，带偏移的时刻）。
     * 旧调用方继续用自然日构造器；时分请求不传日期，校验由 Availability 统一完成。
     */
    public record Dates(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                        LocalDate startDate, LocalDate endDate,
                        OffsetDateTime startAt, OffsetDateTime endAt,
                        Long pickupStoreId, Long returnStoreId, Long protectionPlanId,
                        @Size(max = 32) String couponCode, @Size(max = 24) String packageCode,
                        boolean usePoints) {
        public Dates(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                     Long pickup, Long ret, Long plan, String couponCode, String packageCode) {
            this(id, start, end, startAt, endAt, pickup, ret, plan, couponCode, packageCode, false);
        }
        public Dates(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                     Long pickup, Long ret, Long plan, String couponCode) {
            this(id, start, end, startAt, endAt, pickup, ret, plan, couponCode, null);
        }
        public Dates(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                     Long pickup, Long ret, Long plan) {
            this(id, start, end, startAt, endAt, pickup, ret, plan, null);
        }
        public Dates(String id, LocalDate start, LocalDate end) {
            this(id, start, end, null, null, null, null, null);
        }
        public Dates(String id, LocalDate start, LocalDate end, Long pickup, Long ret) {
            this(id, start, end, null, null, pickup, ret, null);
        }
        public Dates(String id, OffsetDateTime startAt, OffsetDateTime endAt) {
            this(id, null, null, startAt, endAt, null, null, null);
        }
        public Dates(String id, OffsetDateTime startAt, OffsetDateTime endAt, Long pickup, Long ret, Long plan) {
            this(id, null, null, startAt, endAt, pickup, ret, plan);
        }
        public boolean timed() { return startAt != null || endAt != null; }
    }

    public record Booking(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                          LocalDate startDate, LocalDate endDate,
                          OffsetDateTime startAt, OffsetDateTime endAt,
                          @NotBlank String quoteFingerprint, Long pickupStoreId, Long returnStoreId,
                          Long protectionPlanId, @JsonInclude(JsonInclude.Include.NON_NULL) @Size(max = 32) String couponCode,
                          @JsonInclude(JsonInclude.Include.NON_NULL) @Size(max = 24) String packageCode,
                          boolean usePoints) {
        public Booking(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                       String fingerprint, Long pickup, Long ret, Long plan, String couponCode, String packageCode) {
            this(id, start, end, startAt, endAt, fingerprint, pickup, ret, plan, couponCode, packageCode, false);
        }
        public Booking(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                       String fingerprint, Long pickup, Long ret, Long plan, String couponCode) {
            this(id, start, end, startAt, endAt, fingerprint, pickup, ret, plan, couponCode, null);
        }
        public Booking(String id, LocalDate start, LocalDate end, OffsetDateTime startAt, OffsetDateTime endAt,
                       String fingerprint, Long pickup, Long ret, Long plan) {
            this(id, start, end, startAt, endAt, fingerprint, pickup, ret, plan, null);
        }
        public Booking(String id, LocalDate start, LocalDate end, String fingerprint) {
            this(id, start, end, null, null, fingerprint, null, null, null);
        }
        public Booking(String id, LocalDate start, LocalDate end, String fingerprint, Long pickup, Long ret) {
            this(id, start, end, null, null, fingerprint, pickup, ret, null);
        }
        public Booking(String id, OffsetDateTime startAt, OffsetDateTime endAt, String fingerprint,
                       Long pickup, Long ret, Long plan) {
            this(id, null, null, startAt, endAt, fingerprint, pickup, ret, plan);
        }
        public boolean timed() { return startAt != null || endAt != null; }
    }

    public record Appointment(long id, long storeId, LocalDate appointmentDate, int startHour,
                              boolean abnormal, String note, String fee, String status, String reason) {}
    public record Cancellation(@NotBlank String reason, Boolean simulateRefundFailure) {
        public Cancellation(String reason) { this(reason, false); }
    }
    public enum Decision { APPROVE, REJECT }
    public record Review(@NotNull Decision decision, String reason) {}
    public record Page<T>(List<T> items, int page, int size, long total) {}
    public record Settlement(String receiptNo, Instant paidAt, String paidAmount) {}
    public record Receipt(String kind, Instant occurredAt, int mileageKm, String condition, String energyLevel,
                          List<String> photoIds, Long swapChangeId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Order(String id, String orderNo, String vehicleId, String model, LocalDate startDate,
                        LocalDate endDate, OffsetDateTime startAt, OffsetDateTime endAt, int orderVersion,
                        OrderStatus status, String total, Quote quote, String overdueAmount,
                        String paidAmount, Settlement settlement, List<Receipt> receipts, String reason,
                        long pickupStoreId, long returnStoreId, String relocationFee, Appointment appointment,
                        String couponCode, boolean selfReturnPending, boolean vehicleInRepair,
                        String originalRentAmount, String earlyReturnRefund, boolean earlyRefundRequested)
            implements IdempotencyService.Resource {
        public String resourceId() { return id; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EarlyReturnRefund(String orderId, boolean requested, boolean applied,
                                    String originalRentAmount, String rentAmount, String refundAmount,
                                    Instant actualReturnAt, String message) implements IdempotencyService.Resource {
        public String resourceId() { return orderId; }
    }

    public record Row(long id, String orderNo, long userId, long vehicleId, long pricingId,
                      LocalDate startDate, LocalDate endDate, Instant startAt, Instant endAt, int orderVersion,
                      OrderStatus status, String processId,
                      String model, BigDecimal rentAmount, BigDecimal overdueAmount, String quoteSnapshot,
                      long pickupStoreId, long returnStoreId, BigDecimal relocationFee, String couponCode) {}
}
