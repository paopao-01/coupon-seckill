package com.couponseckill.service;

import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.mapper.UserCouponMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

@Service
public class CouponClaimPersistence {

    private static final String PROCESSING = "PROCESSING";
    private static final String APPLIED = "APPLIED";
    private static final String CANCELLED = "CANCELLED";

    private final ClaimDecisionMapper decisions;
    private final CouponStockMapper stock;
    private final UserCouponMapper claims;

    public CouponClaimPersistence(ClaimDecisionMapper decisions, CouponStockMapper stock, UserCouponMapper claims) {
        this.decisions = decisions;
        this.stock = stock;
        this.claims = claims;
    }

    /** 请求决议、库存和领取记录在同一事务提交，锁顺序为决议、库存、领取记录。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Decision apply(long activityId, long userId, String requestId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        Decision decision = lockDecision(activityId, userId, requestId, now);
        if (!PROCESSING.equals(decision.status())) {
            return decision;
        }
        if (stock.lockRemainingStock(activityId) == null) {
            throw new IllegalStateException("Missing stock for activity " + activityId);
        }
        if (claims.lockRequestId(activityId, userId) != null) {
            return complete(decision, CANCELLED, "ALREADY_CLAIMED");
        }
        if (stock.decrementAvailableStock(activityId) != 1) {
            return complete(decision, CANCELLED, "DB_STOCK_EXHAUSTED");
        }
        if (claims.insertClaim(activityId, userId, requestId, now) != 1) {
            throw new IllegalStateException("Coupon claim insert did not affect one row");
        }
        return complete(decision, APPLIED, null);
    }

    /** 在新事务重取同一决议锁，已提交的成功优先于随后到来的取消。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Decision cancelFailedClaim(long activityId, long userId, String requestId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        Decision decision = lockDecision(activityId, userId, requestId, now);
        if (!PROCESSING.equals(decision.status())) {
            return decision;
        }
        String reason = claims.findRequestId(activityId, userId) == null ? "PROCESSING_FAILED" : "ALREADY_CLAIMED";
        return complete(decision, CANCELLED, reason);
    }

    private Decision lockDecision(long activityId, long userId, String requestId, LocalDateTime now) {
        decisions.lockOrInsert(requestId, activityId, userId, now);
        Decision decision = decisions.lock(requestId);
        if (decision == null || decision.activityId() != activityId || decision.userId() != userId) {
            throw new IllegalStateException("Claim decision identity mismatch: " + requestId);
        }
        return decision;
    }

    private Decision complete(Decision decision, String status, String reason) {
        if (decisions.complete(decision.requestId(), status, reason) != 1) {
            throw new IllegalStateException("Could not commit the claim decision: " + decision.requestId());
        }
        return new Decision(decision.requestId(), decision.activityId(), decision.userId(), status, reason);
    }
}
