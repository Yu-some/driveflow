package com.driveflow.modules.user.license;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;

/** C1/C2 驾驶资格的输入、响应与资格校验视图。原始证件号码不进入任何响应。 */
public final class DriverLicenseData {
    private DriverLicenseData() {}

    public record Submit(@NotBlank @Size(max = 40) String verifiedName,
                         @NotBlank @Size(max = 32) String idNumber,
                         @NotBlank @Size(max = 32) String licenseNo,
                         @NotBlank @Size(max = 8) String licenseClass,
                         @NotNull LocalDate validFrom, @NotNull LocalDate validUntil,
                         @NotBlank String frontFileId, @NotBlank String backFileId) {}

    public record Review(@NotNull Boolean approve, @Size(max = 300) String reason,
                         Boolean depositFreeEligible) {}

    public record SubmissionView(long id, String status, String verifiedName, String idNumberMasked,
                                 String licenseNoMasked, String licenseClass, LocalDate validFrom,
                                 LocalDate validUntil, Long frontFileId, Long backFileId,
                                 String rejectReason, Long reviewedBy, Instant reviewedAt, Instant createdAt) {}

    public record LicenseView(String verifiedName, String idNumberMasked, String licenseNoMasked,
                              String licenseClass, LocalDate validFrom, LocalDate validUntil,
                              boolean depositFreeEligible, long submissionId, Instant verifiedAt) {}

    public record Status(String status, boolean eligibleNow, boolean depositFreeEligible,
                         LicenseView license, SubmissionView latestSubmission) {}

    public record Eligibility(String status, boolean eligible, boolean depositFreeEligible,
                              String licenseClass, LocalDate validUntil) {}

    /** 账号列表使用的轻量资格摘要；只含展示状态与日期，不含证件号或文件信息。 */
    public record UserLicenseBrief(long userId, String status, boolean eligibleNow,
                                   boolean depositFreeEligible, LocalDate validUntil) {}
}
