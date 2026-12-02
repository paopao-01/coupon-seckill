package com.couponseckill.service;

import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mq.CouponGrabPublisher;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.PendingClaim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class CouponClaimRecovery {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponClaimRecovery.class);
    private final CouponRedisStore redis;
    private final ClaimDecisionMapper decisions;
    private final CouponClaimPersistence persistence;
    private final CouponGrabPublisher publisher;
    private final CouponGrabService claims;
    private final CouponReliabilityProperties properties;

    public CouponClaimRecovery(CouponRedisStore redis, ClaimDecisionMapper decisions,
                               CouponClaimPersistence persistence, CouponGrabPublisher publisher,
                               CouponGrabService claims, CouponReliabilityProperties properties) {
        this.redis = redis;
        this.decisions = decisions;
        this.persistence = persistence;
        this.publisher = publisher;
        this.claims = claims;
        this.properties = properties;
    }

    public void recoverPending(long activityId) {
        long cutoff = Instant.now().toEpochMilli() - properties.resendIntervalMs();
        long offset = 0;
        List<PendingClaim> page;
        do {
            page = redis.pendingPage(activityId, cutoff, offset, properties.batchSize());
            if (page.isEmpty()) {
                return;
            }
            Map<String, Decision> terminal = decisionsFor(page);
            for (PendingClaim claim : page) {
                try {
                    recover(claim, terminal.get(claim.requestId()));
                } catch (DataAccessException | TransactionException | IllegalArgumentException exception) {
                    LOGGER.warn("Pending recovery deferred, activityId={}, requestId={}, error={}",
                            activityId, claim.requestId(), exception.getClass().getSimpleName());
                }
            }
            // 分页继续越过仍在排队的旧记录。并发移除导致的偏移变化由下一轮重新扫描。
            offset += page.size();
        } while (page.size() == properties.batchSize());
    }

    /** 死信若没有已提交决议，必须与 Redis 中的原始预扣一致才能发起取消。 */
    public boolean recoverDeadLetter(PendingClaim claim, boolean processingFailed) {
        Decision decision = decisions.find(claim.requestId());
        if (decision == null) {
            if (!processingFailed || !redis.ownsPending(claim)) {
                return false;
            }
            decision = persistence.cancel(claim.activityId(), claim.userId(), claim.requestId(), "PROCESSING_FAILED");
        }
        if (!sameIdentity(claim, decision)) {
            return false;
        }
        claims.finishDecision(decision);
        return true;
    }

    Map<String, Decision> decisionsFor(List<PendingClaim> page) {
        return decisions.findBatch(page.stream().map(PendingClaim::requestId).toList()).stream()
                .collect(Collectors.toMap(Decision::requestId, Function.identity()));
    }

    static boolean sameIdentity(PendingClaim claim, Decision decision) {
        return claim.activityId() == decision.activityId() && claim.userId() == decision.userId();
    }

    private void recover(PendingClaim claim, Decision decision) {
        if (decision == null && redis.closePublish(claim, properties.publishWindowMs(), properties.confirmTimeoutMs())) {
            decision = persistence.cancel(claim.activityId(), claim.userId(), claim.requestId(), "PUBLISH_FAILED");
            LOGGER.info("Expired publish settled, activityId={}, requestId={}, status={}",
                    claim.activityId(), claim.requestId(), decision.status());
        }
        if (decision == null) {
            publisher.resend(claim);
            return;
        }
        if (!sameIdentity(claim, decision)) {
            throw new IllegalArgumentException("Pending claim identity mismatch");
        }
        claims.finishDecision(decision);
    }
}
