package com.driveflow.modules.user.license;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.PageResult;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileData;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.license.DriverLicenseData.Review;
import com.driveflow.modules.user.license.DriverLicenseData.Status;
import com.driveflow.modules.user.license.DriverLicenseData.SubmissionView;
import com.driveflow.modules.user.license.DriverLicenseData.Submit;
import com.driveflow.modules.user.license.DriverLicenseData.UserLicenseBrief;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class DriverLicenseController {
    private final DriverLicenseService licenses;
    private final FileStorageService files;

    public DriverLicenseController(DriverLicenseService licenses, FileStorageService files) {
        this.licenses = licenses;
        this.files = files;
    }

    @GetMapping("/me/driver-license")
    public ApiResponse<Status> status(@AuthenticationPrincipal UserView actor) {
        return ApiResponse.ok(licenses.status(actor));
    }

    @PostMapping("/me/driver-license/files")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<FileData.Result> upload(@AuthenticationPrincipal UserView actor,
                                               @RequestParam("file") MultipartFile file) {
        var uploaded = files.uploadLicenseDocument(actor, file);
        return ApiResponse.ok(new FileData.Result(Long.toString(uploaded.id())));
    }

    @PostMapping("/me/driver-license/submissions")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SubmissionView> submit(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Submit input) {
        return ApiResponse.ok(licenses.submit(actor, input));
    }

    @GetMapping("/admin/driver-license-submissions")
    public ApiResponse<PageResult<SubmissionView>> list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ApiResponse.ok(licenses.list(status, page, size));
    }

    @GetMapping("/admin/driver-license-submissions/{id}")
    public ApiResponse<SubmissionView> detail(@PathVariable long id) {
        return ApiResponse.ok(licenses.detail(id));
    }

    @GetMapping("/admin/driver-license-statuses")
    public ApiResponse<List<UserLicenseBrief>> statuses(@RequestParam List<Long> userIds) {
        return ApiResponse.ok(licenses.statuses(userIds.stream().limit(100).toList()));
    }

    @PostMapping("/admin/driver-license-submissions/{id}/decision")
    public ApiResponse<SubmissionView> review(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                              @Valid @RequestBody Review input) {
        return ApiResponse.ok(licenses.review(actor, id, input));
    }
}
