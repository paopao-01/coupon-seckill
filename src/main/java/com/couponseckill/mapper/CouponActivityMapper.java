package com.couponseckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.couponseckill.entity.CouponActivity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface CouponActivityMapper extends BaseMapper<CouponActivity> {

    // MyBatis 按列顺序填充 ActivityWindow 的构造参数，调整查询时需保持两者顺序一致。
    @Select("SELECT start_time, end_time FROM coupon_activity WHERE id = #{activityId}")
    ActivityWindow findWindow(@Param("activityId") long activityId);

    @Select("""
            SELECT id, name, total_stock, start_time, end_time
            FROM coupon_activity
            WHERE end_time > #{now}
            ORDER BY start_time, id
            LIMIT #{limit}
            """)
    List<ActivitySummary> findUnended(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("SELECT id FROM coupon_activity WHERE id > #{afterId} ORDER BY id LIMIT #{limit}")
    List<Long> scanIds(@Param("afterId") long afterId, @Param("limit") int limit);

    record ActivityWindow(LocalDateTime startTime, LocalDateTime endTime) {
    }

    record ActivitySummary(long id, String name, int totalStock, LocalDateTime startTime, LocalDateTime endTime) {
    }
}
