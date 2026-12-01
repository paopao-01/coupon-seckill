package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponActivityMapper.ActivityWindow;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.vo.CouponGrabView;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class CouponGrabService {

    private static final String SUCCESS = "SUCCESS";

    private final CouponActivityMapper activityMapper;
    private final CouponStockMapper stockMapper;
    private final UserCouponMapper userCouponMapper;

    public CouponGrabService(CouponActivityMapper activityMapper, CouponStockMapper stockMapper,
                             UserCouponMapper userCouponMapper) {
        this.activityMapper = activityMapper;
        this.stockMapper = stockMapper;
        this.userCouponMapper = userCouponMapper;
    }

    /**
     * 同步领取一张优惠券。库存改动和领取记录一并提交，重复领取会抛出携带原请求 ID 的业务异常。
     */
    @Transactional
    public CouponGrabView grab(GrabCouponRequest request) {
        long activityId = parseId(request.activityId());
        long userId = parseId(request.userId());
        ActivityWindow window = activityMapper.findWindow(activityId);
        if (window == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACTIVITY_NOT_FOUND", "活动不存在");
        }
        // 活动窗口采用 [startTime, endTime)，按数据库的 UTC 毫秒精度比较。
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        if (now.isBefore(window.startTime())) {
            throw new ApiException(HttpStatus.CONFLICT, "ACTIVITY_NOT_STARTED", "活动尚未开始");
        }
        if (!now.isBefore(window.endTime())) {
            throw new ApiException(HttpStatus.CONFLICT, "ACTIVITY_ENDED", "活动已结束");
        }

        String existingRequestId = userCouponMapper.findRequestId(activityId, userId);
        if (existingRequestId != null) {
            throw alreadyClaimed(existingRequestId);
        }
        Integer remainingStock = stockMapper.findRemainingStock(activityId);
        if (remainingStock == null) {
            throw new IllegalStateException("Missing stock for activity " + activityId);
        }
        if (remainingStock <= 0) {
            throw new ApiException(HttpStatus.CONFLICT, "SOLD_OUT", "优惠券已抢完");
        }

        // 阶段 1 基线使用先读后写，用于在本地隔离环境观察并发更新丢失。
        if (stockMapper.writeBaselineStock(activityId, remainingStock - 1) != 1) {
            throw new IllegalStateException("Baseline stock update did not affect one row");
        }
        String requestId = UUID.randomUUID().toString();
        try {
            if (userCouponMapper.insertClaim(activityId, userId, requestId, now) != 1) {
                throw new IllegalStateException("Coupon claim insert did not affect one row");
            }
        } catch (DuplicateKeyException exception) {
            // 唯一索引冲突时取回已提交的请求 ID，抛出异常让事务回滚本次已写入的库存。
            String winningRequestId = userCouponMapper.lockRequestId(activityId, userId);
            if (winningRequestId != null) {
                throw alreadyClaimed(winningRequestId);
            }
            throw exception;
        }
        return new CouponGrabView(requestId, SUCCESS);
    }

    private long parseId(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "活动或用户 ID 超出范围");
        }
    }

    private ApiException alreadyClaimed(String requestId) {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_CLAIMED", "该用户已领取优惠券",
                new CouponGrabView(requestId, SUCCESS));
    }
}
