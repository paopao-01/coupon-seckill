package com.couponseckill.service;

import com.alibaba.csp.sentinel.Entry;
import com.couponseckill.common.ApiException;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.mq.CouponGrabPublisher;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.Reservation;
import com.couponseckill.vo.CouponGrabView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponGrabServiceTest {

    private static final GrabCouponRequest REQUEST = new GrabCouponRequest("42", "2001");
    private static final String REQUEST_ID = "536a8849-b69b-433b-80f9-c41ef496f6a9";
    private static final long RESERVED_AT_MS = 1796436900000L;

    @Mock
    private CouponRedisStore redis;
    @Mock
    private CouponClaimPersistence persistence;
    @Mock
    private CouponGrabPublisher publisher;
    @Mock
    private CouponActivityMapper activities;
    @Mock
    private UserCouponMapper claims;
    @Mock
    private ClaimDecisionMapper decisions;
    @Mock
    private CouponGrabRateLimiter rateLimiter;
    @InjectMocks
    private CouponGrabService service;

    @Test
    void publishesWithTheRedisTimestampWithoutWritingMySql() {
        reserve();
        Entry entry = mock(Entry.class);
        when(rateLimiter.enter()).thenReturn(entry);

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("PENDING");
        var order = inOrder(rateLimiter, redis, publisher, entry);
        order.verify(rateLimiter).enter();
        order.verify(rateLimiter).checkUser(2001);
        order.verify(redis).reserve(42, 2001, result.requestId());
        order.verify(publisher).publish(result.requestId(), 42, 2001, RESERVED_AT_MS);
        order.verify(entry).close();
        verifyNoInteractions(persistence);
    }

    @Test
    void skipsTheUserCounterAndReservationWhenSentinelBlocks() {
        when(rateLimiter.enter()).thenThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "QPS"));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("RATE_LIMITED"));

        verify(rateLimiter).enter();
        org.mockito.Mockito.verifyNoMoreInteractions(rateLimiter);
        verifyNoInteractions(redis, publisher, persistence);
    }

    @Test
    void closesTheSentinelEntryAndSkipsReservationWhenTheUserIsLimited() {
        Entry entry = mock(Entry.class);
        when(rateLimiter.enter()).thenReturn(entry);
        doThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "用户限频"))
                .when(rateLimiter).checkUser(2001);

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        verify(entry).close();
        verifyNoInteractions(redis, publisher, persistence);
    }

    @Test
    void rejectsSoldOutInRedisWithoutWritingMySql() {
        when(redis.reserve(eq(42L), eq(2001L), anyString())).thenReturn(new Reservation("SOLD_OUT", REQUEST_ID, 0));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("SOLD_OUT"));
        verifyNoInteractions(publisher, persistence, activities, claims, decisions);
    }

    @Test
    void reusesThePendingRequestIdWithoutStartingAnotherWrite() {
        when(redis.reserve(eq(42L), eq(2001L), anyString())).thenReturn(new Reservation("PENDING", REQUEST_ID, 0));

        assertThat(service.grab(REQUEST)).isEqualTo(new CouponGrabView(REQUEST_ID, "PENDING"));
        verifyNoInteractions(publisher, persistence);
    }

    @Test
    void returnsTheOriginalSuccessAfterRedisDuplicateDetection() {
        when(redis.reserve(eq(42L), eq(2001L), anyString()))
                .thenReturn(new Reservation("ALREADY_CLAIMED", REQUEST_ID, 0));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.code()).isEqualTo("ALREADY_CLAIMED");
                    assertThat(error.data()).isEqualTo(new CouponGrabView(REQUEST_ID, "SUCCESS"));
                });
        verifyNoInteractions(publisher, persistence);
    }

    @Test
    void finalizesFailureOnlyAfterCancellationIsCommitted() {
        when(persistence.apply(42, 2001, REQUEST_ID))
                .thenReturn(new Decision(REQUEST_ID, 42, 2001, "CANCELLED", "DB_STOCK_EXHAUSTED"));

        service.completeClaim(42, 2001, REQUEST_ID);

        var order = inOrder(persistence, redis);
        order.verify(persistence).apply(42, 2001, REQUEST_ID);
        order.verify(redis).finish(42, 2001, REQUEST_ID, new CouponGrabView(REQUEST_ID, "FAILED", "DB_STOCK_EXHAUSTED"));
    }

    @Test
    void leavesTheReservationPendingWhenMySqlCannotDecide() {
        when(persistence.apply(42, 2001, REQUEST_ID))
                .thenThrow(new DataAccessResourceFailureException("write failed"));

        assertThatExceptionOfType(DataAccessResourceFailureException.class)
                .isThrownBy(() -> service.completeClaim(42, 2001, REQUEST_ID));
        verifyNoInteractions(redis);
    }

    @Test
    void leavesTheReservationPendingWhenPublishFails() {
        reserve();
        org.mockito.Mockito.doThrow(new AmqpException("broker unavailable"))
                .when(publisher).publish(anyString(), eq(42L), eq(2001L), eq(RESERVED_AT_MS));

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("PENDING");
        verify(redis).reserve(42, 2001, result.requestId());
        org.mockito.Mockito.verifyNoMoreInteractions(redis);
        verifyNoInteractions(persistence);
    }

    @Test
    void publishesTheOriginalReservationWhenRedisResponseIsLost() {
        when(redis.reserve(eq(42L), eq(2001L), anyString()))
                .thenThrow(new DataAccessResourceFailureException("response lost"));
        when(redis.recoverReservation(eq(42L), eq(2001L), anyString())).thenAnswer(invocation ->
                new Reservation("RESERVED", invocation.getArgument(2), RESERVED_AT_MS));

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("PENDING");
        verify(publisher).publish(result.requestId(), 42, 2001, RESERVED_AT_MS);
        verifyNoInteractions(persistence);
    }

    @Test
    void recoversAnAlreadyCommittedResultFromPendingRedisState() {
        when(redis.result(42, 2001)).thenReturn(new CouponGrabView(REQUEST_ID, "PENDING"));
        when(decisions.find(REQUEST_ID)).thenReturn(new Decision(REQUEST_ID, 42, 2001, "APPLIED", null));

        CouponGrabView result = service.result(REQUEST);

        assertThat(result).isEqualTo(new CouponGrabView(REQUEST_ID, "SUCCESS"));
        verify(redis).finish(42, 2001, REQUEST_ID, result);
    }

    @Test
    void fallsBackToMySqlOnACacheMiss() {
        when(claims.findRequestId(42, 2001)).thenReturn(REQUEST_ID);

        assertThat(service.result(REQUEST)).isEqualTo(new CouponGrabView(REQUEST_ID, "SUCCESS"));
        verifyNoInteractions(rateLimiter);
    }

    @Test
    void rejectsIdsAboveLongRangeBeforeCallingRedis() {
        assertThatExceptionOfType(ApiException.class)
                .isThrownBy(() -> service.grab(new GrabCouponRequest("42", "9223372036854775808")))
                .satisfies(error -> assertThat(error.code()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(rateLimiter, redis, publisher, persistence, activities, claims, decisions);
    }

    private void reserve() {
        when(redis.reserve(eq(42L), eq(2001L), anyString()))
                .thenAnswer(invocation -> new Reservation("RESERVED", invocation.getArgument(2), RESERVED_AT_MS));
    }
}
