package com.driveflow.modules.handover;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/** 出车 / 还车交接表单。photoIds 为已上传的交接凭证文件编号，字段必填但可为空数组。 */
public record HandoverInput(@NotNull @Min(0) Integer mileageKm,
                            @NotBlank String condition,
                            @NotNull List<String> photoIds, boolean maintenance, String energyLevel) {
    public HandoverInput(Integer mileage, String note, List<String> photos) {
        this(mileage, note, photos, false, null);
    }
    public HandoverInput(Integer mileage, String note, List<String> photos, boolean maintenance) {
        this(mileage, note, photos, maintenance, null);
    }
}
