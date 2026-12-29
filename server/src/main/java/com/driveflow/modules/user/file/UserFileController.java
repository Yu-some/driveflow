package com.driveflow.modules.user.file;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileData.Result;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 普通用户的自助交接/服务工单照片上传；私有文件仍按订单授权在 GET /files/{id} 读取。 */
@RestController
@RequestMapping("/api/v1/me/files")
public class UserFileController {
    private final FileStorageService files;

    public UserFileController(FileStorageService files) {
        this.files = files;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Result> upload(@AuthenticationPrincipal UserView actor,
                                      @RequestParam("scope") String scope,
                                      @RequestParam("file") MultipartFile file) {
        FileData.Uploaded uploaded = files.uploadUserPhoto(actor, scope, file);
        return ApiResponse.ok(new Result(Long.toString(uploaded.id())));
    }
}
