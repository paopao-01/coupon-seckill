package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponActivityMapper.ActivityWindow;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.Reservation;
import com.couponseckill.vo.CouponGrabView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class CouponGrabService {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponGrabService.class);

    private final CouponRedisStore redis;
    private final CouponClaimPersistence persistence;
    private final CouponActivityMapper activities;
    private final UserCouponMapper claims;
    private final ClaimDecisionMapper decisions;

    public CouponGrabService(CouponRedisStore redis, CouponClaimPersistence persistence,
                             CouponActivityMapper activities, UserCouponMapper claims, ClaimDecisionMapper decisions) {
        this.redis = redis;
        this.persistence = persistence;
        this.activities = activities;
        this.claims = claims;
        this.decisions = decisions;
    }

    /** Redis 预扣后同步提交 MySQL。终态暂时未知时保留预扣并返回原请求 ID。 */
    public CouponGrabView grab(GrabCouponRequest request) {
        long activityId = parseId(request.activityId());
        long userId = parseId(request.userId());
        String requestId = UUID.randomUUID().toString();
        Reservation reservation;
        try {
            reservation = redis.reserve(activityId, userId, requestId);
        } catch (DataAccessException exception) {
            // Lua 可能已执行完成，只有读到本次 PENDING 时才能确认已受理。
            try {
                CouponGrabView cached = redis.result(activityId, userId);
                if (cached != null && requestId.equals(cached.requestId()) && "PENDING".equals(cached.status())) {
                    return cached;
                }
            } catch (DataAccessException verificationFailure) {
                LOGGER.warn("Reservation status unavailable, activityId={}, requestId={}", activityId, requestId);
            }
            throw unavailable();
        }

        switch (reservation.code()) {
            case "RESERVED" -> { }
            case "PENDING" -> { return new CouponGrabView(reservation.requestId(), "PENDING"); }
            case "ALREADY_CLAIMED" -> throw alreadyClaimed(success(reservation.requestId()));
            case "SOLD_OUT" -> throw soldOut(null);
            case "NOT_STARTED" -> throw conflict("ACTIVITY_NOT_STARTED", "活动尚未开始");
            case "ENDED" -> throw conflict("ACTIVITY_ENDED", "活动已结束");
            case "NOT_READY" -> throw activityNotReady(activityId);
            default -> {
                LOGGER.warn("Invalid reservation state, activityId={}, requestId={}, code={}",
                        activityId, requestId, reservation.code());
                throw unavailable();
            }
        }

        Decision decision;
        try {
            decision = persistence.apply(activityId, userId, requestId);
        } catch (DataAccessException | TransactionException | IllegalStateException exception) {
            LOGGER.warn("Claim commit failed, activityId={}, requestId={}, error={}",
                    activityId, requestId, exception.getClass().getSimpleName());
            try {
                decision = persistence.cancelFailedClaim(activityId, userId, requestId);
            } catch (DataAccessException | TransactionException | IllegalStateException cancellationFailure) {
                LOGGER.warn("Claim decision deferred, activityId={}, requestId={}, error={}",
                        activityId, requestId, cancellationFailure.getClass().getSimpleName());
                return new CouponGrabView(requestId, "PENDING");
            }
        }

        CouponGrabView result;
        try {
            result = outcome(decision);
        } catch (DataAccessException exception) {
            return new CouponGrabView(requestId, "PENDING");
        }

        finish(decision, result);
        if ("ALREADY_CLAIMED".equals(decision.failureReason())) {
            throw alreadyClaimed(result);
        }
        if ("DB_STOCK_EXHAUSTED".equals(decision.failureReason())) {
            throw soldOut(result);
        }
        if ("FAILED".equals(result.status())) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "领取处理失败", result);
        }
        return result;
    }

    /** 排队记录按原请求 ID 核对 MySQL 终态，并在已有终态时补做 Redis 收尾。 */
    public CouponGrabView result(GrabCouponRequest request) {
        long activityId = parseId(request.activityId());
        long userId = parseId(request.userId());
        CouponGrabView cached = null;
        boolean cacheAvailable = true;
        try {
            cached = redis.result(activityId, userId);
        } catch (DataAccessException exception) {
            cacheAvailable = false;
        }

        if (cached != null) {
            if (!"PENDING".equals(cached.status())) {
                return cached;
            }
            try {
                Decision decision = decisions.find(cached.requestId());
                if (decision != null && decision.activityId() == activityId && decision.userId() == userId) {
                    CouponGrabView terminal = outcome(decision);
                    finish(decision, terminal);
                    return terminal;
                }
            } catch (DataAccessException exception) {
                LOGGER.debug("Claim decision lookup deferred for requestId={}", cached.requestId());
            }
            return cached;
        }

        try {
            String winner = claims.findRequestId(activityId, userId);
            if (winner != null) {
                return success(winner);
            }
            if (!cacheAvailable) {
                throw unavailable();
            }
            Decision cancelled = decisions.findLatestCancellation(activityId, userId);
            if (cancelled != null) {
                return outcome(cancelled);
            }
            if (!redis.isReady(activityId)) {
                ActivityWindow window = activities.findWindow(activityId);
                if (window == null) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "ACTIVITY_NOT_FOUND", "活动不存在");
                }
                if (LocalDateTime.now(ZoneOffset.UTC).isBefore(window.endTime())) {
                    throw unavailable();
                }
            }
        } catch (DataAccessException exception) {
            throw unavailable();
        }
        throw new ApiException(HttpStatus.NOT_FOUND, "RESULT_NOT_FOUND", "领取结果不存在");
    }

    private CouponGrabView outcome(Decision decision) {
        if ("APPLIED".equals(decision.status())) {
            return success(decision.requestId());
        }
        if (!"CANCELLED".equals(decision.status())) {
            throw new DataRetrievalFailureException("Missing terminal claim decision");
        }
        if ("ALREADY_CLAIMED".equals(decision.failureReason())) {
            String winner = claims.findRequestId(decision.activityId(), decision.userId());
            if (winner == null) {
                throw new DataRetrievalFailureException("Missing successful claim for cancellation");
            }
            return success(winner);
        }
        return new CouponGrabView(decision.requestId(), "FAILED", decision.failureReason());
    }

    private void finish(Decision decision, CouponGrabView result) {
        try {
            if (redis.finish(decision.activityId(), decision.userId(), decision.requestId(), result)) {
                return;
            }
        } catch (DataAccessException exception) {
            LOGGER.debug("Redis finalization unavailable for requestId={}", decision.requestId());
        }
        LOGGER.warn("Redis finalization deferred, activityId={}, requestId={}", decision.activityId(), decision.requestId());
    }

    private ApiException activityNotReady(long activityId) {
        try {
            ActivityWindow window = activities.findWindow(activityId);
            if (window == null) {
                return new ApiException(HttpStatus.NOT_FOUND, "ACTIVITY_NOT_FOUND", "活动不存在");
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            if (now.isBefore(window.startTime())) {
                return conflict("ACTIVITY_NOT_STARTED", "活动尚未开始");
            }
            if (!now.isBefore(window.endTime())) {
                return conflict("ACTIVITY_ENDED", "活动已结束");
            }
        } catch (DataAccessException exception) {
            return unavailable();
        }
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ACTIVITY_NOT_READY", "活动库存尚未就绪");
    }

    private long parseId(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "活动或用户 ID 超出范围");
        }
    }

    private static CouponGrabView success(String requestId) {
        return new CouponGrabView(requestId, "SUCCESS");
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private static ApiException alreadyClaimed(CouponGrabView outcome) {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_CLAIMED", "该用户已领取优惠券", outcome);
    }

    private static ApiException soldOut(CouponGrabView outcome) {
        return new ApiException(HttpStatus.CONFLICT, "SOLD_OUT", "优惠券已抢完", outcome);
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "领取状态暂时不可用");
    }
}
