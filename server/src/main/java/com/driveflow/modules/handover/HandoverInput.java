package com.driveflow.modules.handover;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/** 出车 / 还车交接表单。photoIds 为已上传的交接凭证文件编号，可空。 */
public record HandoverInput(@NotNull @Min(0) Integer mileageKm,
                            @NotBlank String condition,
                            List<String> photoIds) {
}
