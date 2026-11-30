package com.couponseckill.vo;

import java.time.Instant;

public record ActivityView(
        String activityId,
        String name,
        int totalStock,
        Instant startTime,
        Instant endTime,
        String status,
        boolean ready
) {
}
