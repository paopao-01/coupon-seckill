package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.mapper.CouponStockMapper.StockAudit;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.mapper.UserCouponMapper.ClaimedUser;
import com.couponseckill.mq.CouponQueueMaintenance;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.PendingClaim;
import com.couponseckill.redis.CouponRedisStore.StockCache;
import com.couponseckill.vo.StockReconcileView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class CouponStockReconciliation {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponStockReconciliation.class);
    private final CouponStockMapper stock;
    private final UserCouponMapper users;
    private final CouponRedisStore redis;
    private final CouponClaimRecovery recovery;
    private final CouponGrabService claims;
    private final CouponQueueMaintenance queues;
    private final CouponReliabilityProperties properties;

    public CouponStockReconciliation(CouponStockMapper stock, UserCouponMapper users, CouponRedisStore redis,
                                     CouponClaimRecovery recovery, CouponGrabService claims, CouponQueueMaintenance queues,
                                     CouponReliabilityProperties properties) {
        this.stock = stock;
        this.users = users;
        this.redis = redis;
        this.recovery = recovery;
        this.claims = claims;
        this.queues = queues;
        this.properties = properties;
    }

    /** 在线任务仅根据已有终态收尾。管理修复可在关闸和队列收敛后重建活动缓存。 */
    public StockReconcileView manual(long activityId, boolean repair) {
        return reconcile(activityId, repair, repair);
    }

    public void periodic(long activityId) {
        reconcile(activityId, true, false);
    }

    private synchronized StockReconcileView reconcile(long activityId, boolean settle, boolean allowRebuild) {
        Observation first = inspect(activityId, settle);
        // 两端读取时刻不同，复核不稳定快照和漂移，再决定是否告警或进入维护。
        Observation last = "CONSISTENT".equals(first.outcome()) ? first : inspect(activityId, false);
        String outcome = last.outcome();
        if ("CONSISTENT".equals(outcome) && first.finishedCount() > 0) {
            outcome = "REPAIRED";
        }
        StockCache cache = last.cache();
        if (allowRebuild && last.db().isConsistent() && last.stable() && cache != null
                && Long.valueOf(0).equals(cache.pendingEntries())
                && ("DRIFT".equals(outcome) || "closed".equals(cache.gate()))) {
            if (rebuild(last.db())) {
                last = inspect(activityId, false);
                outcome = "CONSISTENT".equals(last.outcome()) ? "REPAIRED" : "DEFERRED";
            } else {
                outcome = "DEFERRED";
            }
        }
        if (last.overdueConfirmed() > 0) {
            LOGGER.warn("Confirmed claims still pending, activityId={}, count={}", activityId, last.overdueConfirmed());
        }
        if ("DRIFT".equals(outcome) || "DEFERRED".equals(outcome)) {
            LOGGER.warn("Stock reconciliation {}, activityId={}, dbRemaining={}, redisRemaining={}, pending={}",
                    outcome, activityId, last.db().dbRemaining(), last.redisRemaining(), last.pending());
        }
        return new StockReconcileView(Long.toString(activityId), last.db().totalStock(), last.db().claimed(),
                last.db().dbRemaining(), last.redisRemaining(), last.pending(), outcome);
    }

    private Observation inspect(long activityId, boolean settle) {
        StockAudit db = stock.audit(activityId);
        if (db == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACTIVITY_NOT_FOUND", "活动不存在");
        }
        StockCache cache = null;
        try {
            cache = redis.stockSnapshot(activityId);
            if (cache.pendingEntries() == null) {
                return new Observation(db, cache, null, 0, 0, false, false);
            }
            long cutoff = Instant.now().toEpochMilli() - properties.publishWindowMs();
            long owned = 0;
            long overdue = 0;
            int finished = 0;
            boolean invalid = false;
            boolean cancellationPending = false;
            long offset = 0;
            for (long scanned = 0; scanned < cache.pendingEntries();) {
                List<PendingClaim> page = redis.pendingPage(activityId, Long.MAX_VALUE, offset, properties.batchSize());
                if (page.isEmpty()) {
                    break;
                }
                Map<String, Decision> decisions = recovery.decisionsFor(page);
                List<PendingClaim> undecided = new ArrayList<>();
                int removed = 0;
                for (PendingClaim claim : page) {
                    Decision decision = decisions.get(claim.requestId());
                    if (decision == null) {
                        undecided.add(claim);
                    } else if (!CouponClaimRecovery.sameIdentity(claim, decision)) {
                        invalid = true;
                    } else if (settle && claims.finishDecision(decision)) {
                        removed++;
                    } else if ("CANCELLED".equals(decision.status())) {
                        cancellationPending = true;
                    }
                }
                var counts = redis.countOwned(activityId, undecided, cutoff);
                owned += counts.owned();
                overdue += counts.overdueConfirmed();
                invalid |= counts.owned() != undecided.size();
                finished += removed;
                scanned += page.size();
                offset += page.size() - removed;
            }
            boolean stable = cache.equals(redis.stockSnapshot(activityId)) && db.equals(stock.audit(activityId));
            Long pending = stable && !invalid ? owned : null;
            return new Observation(db, cache, pending, overdue, finished, stable, cancellationPending);
        } catch (DataAccessException exception) {
            LOGGER.debug("Stock observation unavailable, activityId={}, error={}", activityId,
                    exception.getClass().getSimpleName());
            return new Observation(db, cache, null, 0, 0, false, false);
        }
    }

    private boolean rebuild(StockAudit expected) {
        long id = expected.activityId();
        try {
            if (!redis.closeForRebuild(id, expected.startTime().toInstant(ZoneOffset.UTC).toEpochMilli(),
                    expected.endTime().toInstant(ZoneOffset.UTC).toEpochMilli())) {
                return false;
            }
            return queues.whenDrained(() -> {
                if (!expected.equals(stock.audit(id)) || !redis.resetStock(id, expected.dbRemaining(), properties.batchSize())) {
                    return false;
                }
                long cursor = 0;
                long restored = 0;
                List<ClaimedUser> page;
                do {
                    page = users.scanSuccessful(id, cursor, properties.batchSize());
                    if (!page.isEmpty()) {
                        redis.restoreClaims(id, page);
                        restored += page.size();
                        cursor = page.get(page.size() - 1).userId();
                    }
                } while (page.size() == properties.batchSize());
                // 复核失败时保持关闸，重复执行可从头重建。
                return restored == expected.claimed() && expected.equals(stock.audit(id))
                        && redis.openAfterRebuild(id, expected.dbRemaining(), expected.claimed());
            });
        } catch (AmqpException | DataAccessException exception) {
            LOGGER.warn("Stock rebuild deferred, activityId={}, error={}", id, exception.getClass().getSimpleName());
            return false;
        }
    }

    private record Observation(StockAudit db, StockCache cache, Long pending, long overdueConfirmed,
                               int finishedCount, boolean stable, boolean cancellationPending) {
        Integer redisRemaining() {
            return cache == null ? null : cache.remaining();
        }

        String outcome() {
            if (!db.isConsistent()) {
                return "DRIFT";
            }
            if (!stable || pending == null) {
                return "DEFERRED";
            }
            return !cancellationPending && redisRemaining() != null && db.dbRemaining() == redisRemaining() + pending
                    && !"unknown".equals(cache.gate()) ? "CONSISTENT" : "DRIFT";
        }
    }
}
