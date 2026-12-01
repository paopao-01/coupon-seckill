package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.mapper.ClaimDecisionMapper;
import com.couponseckill.mapper.ClaimDecisionMapper.Decision;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.Reservation;
import com.couponseckill.vo.CouponGrabView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponGrabServiceTest {

    private static final GrabCouponRequest REQUEST = new GrabCouponRequest("42", "2001");
    private static final String REQUEST_ID = "536a8849-b69b-433b-80f9-c41ef496f6a9";

    @Mock
    private CouponRedisStore redis;
    @Mock
    private CouponClaimPersistence persistence;
    @Mock
    private CouponActivityMapper activities;
    @Mock
    private UserCouponMapper claims;
    @Mock
    private ClaimDecisionMapper decisions;
    @InjectMocks
    private CouponGrabService service;

    @Test
    void commitsMySqlBeforeFinalizingRedis() {
        reserve();
        when(persistence.apply(eq(42L), eq(2001L), anyString())).thenAnswer(invocation ->
                new Decision(invocation.getArgument(2), 42, 2001, "APPLIED", null));

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("SUCCESS");
        var order = inOrder(redis, persistence);
        order.verify(redis).reserve(42, 2001, result.requestId());
        order.verify(persistence).apply(42, 2001, result.requestId());
        order.verify(redis).finish(42, 2001, result.requestId(), result);
    }

    @Test
    void rejectsSoldOutInRedisWithoutWritingMySql() {
        when(redis.reserve(eq(42L), eq(2001L), anyString())).thenReturn(new Reservation("SOLD_OUT", REQUEST_ID));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("SOLD_OUT"));
        verifyNoInteractions(persistence, activities, claims, decisions);
    }

    @Test
    void reusesThePendingRequestIdWithoutStartingAnotherWrite() {
        when(redis.reserve(eq(42L), eq(2001L), anyString())).thenReturn(new Reservation("PENDING", REQUEST_ID));

        assertThat(service.grab(REQUEST)).isEqualTo(new CouponGrabView(REQUEST_ID, "PENDING"));
        verifyNoInteractions(persistence);
    }

    @Test
    void returnsTheOriginalSuccessAfterRedisDuplicateDetection() {
        when(redis.reserve(eq(42L), eq(2001L), anyString()))
                .thenReturn(new Reservation("ALREADY_CLAIMED", REQUEST_ID));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.code()).isEqualTo("ALREADY_CLAIMED");
                    assertThat(error.data()).isEqualTo(new CouponGrabView(REQUEST_ID, "SUCCESS"));
                });
        verifyNoInteractions(persistence);
    }

    @Test
    void finalizesFailureOnlyAfterCancellationIsCommitted() {
        reserve();
        when(persistence.apply(eq(42L), eq(2001L), anyString()))
                .thenThrow(new DataAccessResourceFailureException("write failed"));
        when(persistence.cancelFailedClaim(eq(42L), eq(2001L), anyString())).thenAnswer(invocation ->
                new Decision(invocation.getArgument(2), 42, 2001, "CANCELLED", "PROCESSING_FAILED"));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> {
                    CouponGrabView failed = (CouponGrabView) error.data();
                    assertThat(failed.status()).isEqualTo("FAILED");
                    assertThat(failed.failureReason()).isEqualTo("PROCESSING_FAILED");
                    var order = inOrder(persistence, redis);
                    order.verify(persistence).cancelFailedClaim(42, 2001, failed.requestId());
                    order.verify(redis).finish(42, 2001, failed.requestId(), failed);
                });
    }

    @Test
    void leavesTheReservationPendingWhenMySqlCannotDecide() {
        reserve();
        when(persistence.apply(eq(42L), eq(2001L), anyString()))
                .thenThrow(new DataAccessResourceFailureException("write failed"));
        when(persistence.cancelFailedClaim(eq(42L), eq(2001L), anyString()))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("PENDING");
        verify(redis).reserve(42, 2001, result.requestId());
        org.mockito.Mockito.verifyNoMoreInteractions(redis);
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
    }

    @Test
    void rejectsIdsAboveLongRangeBeforeCallingRedis() {
        assertThatExceptionOfType(ApiException.class)
                .isThrownBy(() -> service.grab(new GrabCouponRequest("42", "9223372036854775808")))
                .satisfies(error -> assertThat(error.code()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(redis, persistence, activities, claims, decisions);
    }

    private void reserve() {
        when(redis.reserve(eq(42L), eq(2001L), anyString()))
                .thenAnswer(invocation -> new Reservation("RESERVED", invocation.getArgument(2)));
    }
}
