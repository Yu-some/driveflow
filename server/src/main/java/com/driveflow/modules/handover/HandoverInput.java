package com.driveflow.modules.handover;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/**
 * 出车 / 还车交接表单。photoIds 为已上传的交接凭证文件编号，接口契约列为必填：
 * 必须传数组（可为空数组表示没有照片），数组内每个编号都必须是非空白的数字串。
 */
public record HandoverInput(@NotNull @Min(0) Integer mileageKm,
                            @NotBlank String condition,
                            @NotNull List<String> photoIds) {
}
