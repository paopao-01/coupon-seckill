package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponActivityMapper.ActivityWindow;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.mapper.UserCouponMapper;
import com.couponseckill.vo.CouponGrabView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponGrabServiceTest {

    private static final GrabCouponRequest REQUEST = new GrabCouponRequest("42", "2001");

    @Mock
    private CouponActivityMapper activityMapper;
    @Mock
    private CouponStockMapper stockMapper;
    @Mock
    private UserCouponMapper userCouponMapper;
    @InjectMocks
    private CouponGrabService service;

    @Test
    void writesStockAndClaimBeforeReturningSuccess() {
        openActivity();
        when(stockMapper.findRemainingStock(42)).thenReturn(2);
        when(stockMapper.writeBaselineStock(42, 1)).thenReturn(1);
        when(userCouponMapper.insertClaim(eq(42L), eq(2001L), anyString(), any(LocalDateTime.class)))
                .thenReturn(1);

        CouponGrabView result = service.grab(REQUEST);

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.requestId()).matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
        var writes = inOrder(stockMapper, userCouponMapper);
        writes.verify(stockMapper).writeBaselineStock(42, 1);
        writes.verify(userCouponMapper).insertClaim(eq(42L), eq(2001L), eq(result.requestId()),
                any(LocalDateTime.class));
    }

    @Test
    void rejectsUnknownActivityBeforeReadingStock() {
        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(error.code()).isEqualTo("ACTIVITY_NOT_FOUND");
                });
        verifyNoInteractions(stockMapper, userCouponMapper);
    }

    @Test
    void rejectsAnActivityThatHasNotStarted() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        when(activityMapper.findWindow(42)).thenReturn(new ActivityWindow(now.plusHours(1), now.plusHours(2)));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("ACTIVITY_NOT_STARTED"));
        verifyNoInteractions(stockMapper, userCouponMapper);
    }

    @Test
    void rejectsAnEndedActivity() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        when(activityMapper.findWindow(42)).thenReturn(new ActivityWindow(now.minusHours(2), now.minusHours(1)));

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("ACTIVITY_ENDED"));
        verifyNoInteractions(stockMapper, userCouponMapper);
    }

    @Test
    void rejectsSoldOutActivity() {
        openActivity();
        when(stockMapper.findRemainingStock(42)).thenReturn(0);

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> assertThat(error.code()).isEqualTo("SOLD_OUT"));
    }

    @Test
    void returnsExistingClaimWithoutTouchingStock() {
        openActivity();
        when(userCouponMapper.findRequestId(42, 2001)).thenReturn("first-request");

        assertDuplicateClaim();
        verifyNoInteractions(stockMapper);
    }

    @Test
    void returnsWinningClaimWhenConcurrentInsertHitsUniqueIndex() {
        openActivity();
        // 模拟初次判重未发现记录，但另一事务在本次插入前已经成功领取。
        when(stockMapper.findRemainingStock(42)).thenReturn(2);
        when(stockMapper.writeBaselineStock(42, 1)).thenReturn(1);
        when(userCouponMapper.insertClaim(eq(42L), eq(2001L), anyString(), any(LocalDateTime.class)))
                .thenThrow(new DuplicateKeyException("duplicate"));
        when(userCouponMapper.lockRequestId(42, 2001)).thenReturn("first-request");

        assertDuplicateClaim();
    }

    @Test
    void rejectsIdBeyondSignedLongBeforeQueryingDatabase() {
        GrabCouponRequest invalid = new GrabCouponRequest("42", "9223372036854775808");

        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(invalid))
                .satisfies(error -> assertThat(error.code()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(activityMapper, stockMapper, userCouponMapper);
    }

    private void openActivity() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        when(activityMapper.findWindow(42)).thenReturn(new ActivityWindow(now.minusHours(1), now.plusHours(1)));
    }

    private void assertDuplicateClaim() {
        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> service.grab(REQUEST))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.code()).isEqualTo("ALREADY_CLAIMED");
                    assertThat(error.data()).isEqualTo(new CouponGrabView("first-request", "SUCCESS"));
                });
    }
}
