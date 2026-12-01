package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.CreateActivityRequest;
import com.couponseckill.entity.CouponActivity;
import com.couponseckill.entity.CouponStock;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.vo.ActivityView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActivityServiceTest {

    @Mock
    private CouponActivityMapper activityMapper;
    @Mock
    private CouponStockMapper stockMapper;
    @Mock
    private CouponRedisStore redis;
    @Mock
    private PlatformTransactionManager transactionManager;
    @InjectMocks
    private ActivityService activityService;

    @BeforeEach
    void createTransactionStatus() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
    }

    @Test
    void createsActivityAndInitialStockWithUtcTimes() {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.ofHours(8)).plusDays(1).truncatedTo(ChronoUnit.MILLIS);
        OffsetDateTime end = start.plusHours(2);
        returnGeneratedActivityId();
        when(stockMapper.insert(any(CouponStock.class))).thenReturn(1);
        when(redis.warmUp(any(ActivityView.class))).thenReturn(true);

        ActivityView result = activityService.create(request(start, end));

        assertThat(result).isEqualTo(new ActivityView(
                "42", "周末优惠券", 37, start.toInstant(), end.toInstant(), "NOT_STARTED", true));

        ArgumentCaptor<CouponActivity> activity = ArgumentCaptor.forClass(CouponActivity.class);
        ArgumentCaptor<CouponStock> stock = ArgumentCaptor.forClass(CouponStock.class);
        InOrder writes = inOrder(activityMapper, stockMapper, transactionManager, redis);
        writes.verify(activityMapper).insert(activity.capture());
        writes.verify(stockMapper).insert(stock.capture());
        writes.verify(transactionManager).commit(any(SimpleTransactionStatus.class));
        writes.verify(redis).warmUp(any(ActivityView.class));
        assertThat(activity.getValue())
                .extracting("name", "totalStock", "startTime", "endTime")
                .containsExactly("周末优惠券", 37,
                        LocalDateTime.ofInstant(start.toInstant(), ZoneOffset.UTC),
                        LocalDateTime.ofInstant(end.toInstant(), ZoneOffset.UTC));
        assertThat(stock.getValue())
                .extracting("activityId", "remainStock", "version")
                .containsExactly(42L, 37, 0L);
    }

    @Test
    void marksAnActivityInsideItsWindowAsActive() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        returnGeneratedActivityId();
        when(stockMapper.insert(any(CouponStock.class))).thenReturn(1);

        ActivityView result = activityService.create(request(now.minusHours(1), now.plusHours(1)));

        assertThat(result.status()).isEqualTo("ACTIVE");
    }

    @Test
    void returnsCommittedActivityWhenRedisWarmUpFails() {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1);
        returnGeneratedActivityId();
        when(stockMapper.insert(any(CouponStock.class))).thenReturn(1);
        when(redis.warmUp(any(ActivityView.class))).thenThrow(new DataAccessResourceFailureException("Redis unavailable"));

        ActivityView result = activityService.create(request(start, start.plusHours(1)));

        assertThat(result.activityId()).isEqualTo("42");
        assertThat(result.ready()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidWindows")
    void rejectsInvalidActivityWindowsBeforeWriting(String scenario, String start, String end) {
        CreateActivityRequest request = new CreateActivityRequest("周末优惠券", 37, start, end);

        assertThatExceptionOfType(ApiException.class)
                .isThrownBy(() -> activityService.create(request))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(error.code()).isEqualTo("INVALID_ARGUMENT");
                });
        verifyNoInteractions(activityMapper, stockMapper);
    }

    @Test
    void doesNotInsertStockWhenTheActivityHasNoGeneratedId() {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1);
        when(activityMapper.insert(any(CouponActivity.class))).thenReturn(1);

        assertThatIllegalStateException().isThrownBy(() -> activityService.create(request(start, start.plusHours(1))));

        verifyNoInteractions(stockMapper);
    }

    @Test
    void failsCreationWhenInitialStockIsNotInserted() {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1);
        returnGeneratedActivityId();
        when(stockMapper.insert(any(CouponStock.class))).thenReturn(0);

        assertThatIllegalStateException()
                .isThrownBy(() -> activityService.create(request(start, start.plusHours(1))))
                .withMessage("Initial stock insert did not affect one row");
    }

    private static Stream<Arguments> invalidWindows() {
        OffsetDateTime future = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1);
        return Stream.of(
                Arguments.of("invalid calendar date", "2026-02-30T09:00:00Z", future.toString()),
                Arguments.of("expired activity", "2000-01-01T09:00:00Z", "2000-01-01T10:00:00Z"),
                Arguments.of("same start and end instant", future.toString(),
                        future.withOffsetSameInstant(ZoneOffset.ofHours(8)).toString()),
                Arguments.of("end before start", future.toString(), future.minusHours(1).toString())
        );
    }

    private static CreateActivityRequest request(OffsetDateTime start, OffsetDateTime end) {
        return new CreateActivityRequest("周末优惠券", 37, start.toString(), end.toString());
    }

    private void returnGeneratedActivityId() {
        // 模拟 MyBatis 将数据库生成的主键回填给实体，供后续插入库存引用。
        when(activityMapper.insert(any(CouponActivity.class))).thenAnswer(invocation -> {
            CouponActivity activity = invocation.getArgument(0);
            ReflectionTestUtils.setField(activity, "id", 42L);
            return 1;
        });
    }
}
