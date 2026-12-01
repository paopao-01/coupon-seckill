package com.couponseckill.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record GrabCouponRequest(
        @NotNull @Pattern(regexp = POSITIVE_ID) String activityId,
        @NotNull @Pattern(regexp = POSITIVE_ID) String userId
) {
    // 字符串格式校验拒绝前导零，19 位数字的 Long 上界由服务层解析时校验。
    private static final String POSITIVE_ID = "[1-9][0-9]{0,18}";
}
