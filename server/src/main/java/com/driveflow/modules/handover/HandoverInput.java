package com.driveflow.modules.handover;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** 出车 / 还车交接表单。凭证照片待 C 模块文件接口就绪后接入。 */
public record HandoverInput(@NotNull @Min(0) Integer mileageKm,
                            @NotBlank String condition) {
}
