package com.couponseckill.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record GrabCouponRequest(
        @NotNull @Pattern(regexp = POSITIVE_ID) String activityId,
        @NotNull @Pattern(regexp = POSITIVE_ID) String userId
) {
    private static final String POSITIVE_ID = "[1-9][0-9]{0,18}";
}
