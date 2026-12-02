package com.couponseckill.service;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.couponseckill.common.ApiException;
import com.couponseckill.redis.CouponRedisStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class CouponGrabRateLimiter {

    private static final String RESOURCE = "POST /api/coupons/grab";

    private final CouponRedisStore redis;
    private final int userMaxRequests;
    private final long userWindowMs;

    public CouponGrabRateLimiter(CouponRedisStore redis,
                                 @Value("${coupon.rate.qps:200}") int qps,
                                 @Value("${coupon.rate.user-max-requests:5}") int userMaxRequests,
                                 @Value("${coupon.rate.user-window-ms:1000}") long userWindowMs) {
        if (qps < 1 || userMaxRequests < 1 || userWindowMs < 1) {
            throw new IllegalArgumentException("Coupon rate limits must be positive");
        }
        this.redis = redis;
        this.userMaxRequests = userMaxRequests;
        this.userWindowMs = userWindowMs;

        FlowRule rule = new FlowRule(RESOURCE);
        rule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        rule.setCount(qps);
        FlowRuleManager.loadRules(List.of(rule));
    }

    /** 调用方在抢券处理结束时关闭入口，用 Sentinel 记录该次调用。 */
    public Entry enter() {
        try {
            return SphU.entry(RESOURCE, EntryType.IN);
        } catch (BlockException exception) {
            throw rateLimited("抢券请求过多，请稍后再试");
        }
    }

    public void checkUser(long userId) {
        boolean allowed;
        try {
            allowed = redis.tryAcquireGrab(userId, userMaxRequests, userWindowMs);
        } catch (DataAccessException exception) {
            // 无法确认限频时在预扣前停止，避免 Redis 故障时绕过检查。
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "抢券服务暂时不可用");
        }
        if (!allowed) {
            throw rateLimited("您的抢券请求过于频繁，请稍后再试");
        }
    }

    private static ApiException rateLimited(String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", message);
    }
}
