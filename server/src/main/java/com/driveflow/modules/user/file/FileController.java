package com.driveflow.modules.user.file;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileData.Download;
import com.driveflow.modules.user.file.FileData.Result;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;

@RestController
@RequestMapping("/api/v1/files")
public class FileController {
    private final FileStorageService files;

    public FileController(FileStorageService files) {
        this.files = files;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Result> upload(@AuthenticationPrincipal UserView actor,
                                      @RequestParam("scope") String scope,
                                      @RequestParam("file") MultipartFile file) {
        FileData.Uploaded uploaded = files.upload(actor, scope, file);
        return ApiResponse.ok(new Result(Long.toString(uploaded.id())));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ByteArrayResource> download(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        Download file = files.download(actor, id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mimeType()))
                .contentLength(file.bytes().length)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(file.filename()).build().toString())
                .cacheControl(file.cacheable() ? CacheControl.maxAge(Duration.ofHours(1)).cachePublic()
                        : CacheControl.noStore())
                .body(new ByteArrayResource(file.bytes()));
    }
}
