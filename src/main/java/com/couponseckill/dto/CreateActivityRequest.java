package com.couponseckill.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.hibernate.validator.constraints.CodePointLength;

public record CreateActivityRequest(
        @NotBlank @CodePointLength(max = 100) String name,
        @NotNull @Positive Integer totalStock,
        @NotBlank @Pattern(regexp = OFFSET_TIME) String startTime,
        @NotBlank @Pattern(regexp = OFFSET_TIME) String endTime
) {
    private static final String OFFSET_TIME =
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,3})?(Z|[+-][0-9]{2}:[0-9]{2})";

    public CreateActivityRequest {
        if (name != null) {
            // 先去除首尾空白，让长度校验与最终存入数据库的名称采用同一口径。
            name = name.strip();
        }
    }
}
