package com.couponseckill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("coupon.reliability")
public record CouponReliabilityProperties(
        @DefaultValue("3000") long confirmTimeoutMs,
        @DefaultValue("10000") long resendIntervalMs,
        @DefaultValue("120000") long publishWindowMs,
        @DefaultValue("6") int publishAttempts,
        @DefaultValue("3") int consumeAttempts,
        @DefaultValue("250") long retryDelayMs,
        @DefaultValue("100") int batchSize) {

    public CouponReliabilityProperties {
        if (confirmTimeoutMs < 1 || resendIntervalMs < confirmTimeoutMs || publishWindowMs <= resendIntervalMs
                || publishAttempts < 2 || consumeAttempts < 1 || retryDelayMs < 1 || batchSize < 1) {
            throw new IllegalArgumentException("Invalid coupon reliability properties");
        }
    }
}
