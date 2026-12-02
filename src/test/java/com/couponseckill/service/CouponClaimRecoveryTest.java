package com.couponseckill.service;

import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mq.CouponGrabPublisher;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.PendingClaim;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponClaimRecoveryTest {

    private static final PendingClaim FIRST = new PendingClaim(42, 1001, "request-a", 1);
    private static final PendingClaim SECOND = new PendingClaim(42, 1002, "request-b", 2);

    @Mock private CouponRedisStore redis;
    @Mock private ClaimDecisionMapper decisions;
    @Mock private CouponClaimPersistence persistence;
    @Mock private CouponGrabPublisher publisher;
    @Mock private CouponGrabService claims;
    private CouponClaimRecovery recovery;

    @BeforeEach
    void setUp() {
        recovery = new CouponClaimRecovery(redis, decisions, persistence, publisher, claims,
                new CouponReliabilityProperties(250, 500, 3000, 4, 3, 10, 1));
    }

    @Test
    void scansPastAnOlderPendingItemAndSettlesThePersistedWinner() {
        when(redis.pendingPage(eq(42L), anyLong(), eq(0L), eq(1))).thenReturn(List.of(FIRST));
        when(redis.pendingPage(eq(42L), anyLong(), eq(1L), eq(1))).thenReturn(List.of(SECOND));
        when(redis.pendingPage(eq(42L), anyLong(), eq(2L), eq(1))).thenReturn(List.of());
        when(decisions.findBatch(List.of(FIRST.requestId()))).thenReturn(List.of());
        when(decisions.findBatch(List.of(SECOND.requestId()))).thenReturn(List.of());
        when(redis.closePublish(FIRST, 3000, 250)).thenReturn(false);
        when(redis.closePublish(SECOND, 3000, 250)).thenReturn(true);
        var winner = new Decision(SECOND.requestId(), 42, 1002, "APPLIED", null);
        when(persistence.cancel(42, 1002, SECOND.requestId(), "PUBLISH_FAILED")).thenReturn(winner);

        recovery.recoverPending(42);

        var order = inOrder(redis, publisher, persistence, claims);
        order.verify(publisher).resend(FIRST);
        order.verify(redis).closePublish(SECOND, 3000, 250);
        order.verify(persistence).cancel(42, 1002, SECOND.requestId(), "PUBLISH_FAILED");
        order.verify(claims).finishDecision(winner);
    }

    @Test
    void deadLetterRequiresTrustedOwnershipBeforeCancellation() {
        assertThat(recovery.recoverDeadLetter(FIRST, false)).isFalse();
        verifyNoInteractions(redis, persistence, claims);

        assertThat(recovery.recoverDeadLetter(FIRST, true)).isFalse();
        verify(redis).ownsPending(FIRST);
        verifyNoInteractions(persistence, claims);
    }
}
