package com.couponseckill.job;

import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.service.CouponClaimRecovery;
import com.couponseckill.service.CouponStockReconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.LongConsumer;

@Component
class CouponReliabilityJobs {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponReliabilityJobs.class);
    private final CouponActivityMapper activities;
    private final CouponClaimRecovery recovery;
    private final CouponStockReconciliation reconciliation;
    private final CouponReliabilityProperties properties;

    CouponReliabilityJobs(CouponActivityMapper activities, CouponClaimRecovery recovery,
                          CouponStockReconciliation reconciliation, CouponReliabilityProperties properties) {
        this.activities = activities;
        this.recovery = recovery;
        this.reconciliation = reconciliation;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${coupon.reliability.recovery-delay-ms:1000}")
    void recoverPending() {
        scan(recovery::recoverPending);
    }

    @Scheduled(fixedDelayString = "${coupon.reliability.reconcile-delay-ms:60000}")
    void reconcileStock() {
        scan(reconciliation::periodic);
    }

    private void scan(LongConsumer action) {
        long afterId = 0;
        List<Long> page;
        do {
            page = activities.scanIds(afterId, properties.batchSize());
            for (long activityId : page) {
                try {
                    action.accept(activityId);
                } catch (DataAccessException exception) {
                    LOGGER.warn("Coupon maintenance deferred, activityId={}, error={}",
                            activityId, exception.getClass().getSimpleName());
                }
                afterId = activityId;
            }
        } while (page.size() == properties.batchSize());
    }
}
