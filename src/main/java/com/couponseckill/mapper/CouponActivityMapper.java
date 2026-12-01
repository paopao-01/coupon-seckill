package com.couponseckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.couponseckill.entity.CouponActivity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

public interface CouponActivityMapper extends BaseMapper<CouponActivity> {

    // MyBatis 按列顺序填充 ActivityWindow 的构造参数，调整查询时需保持两者顺序一致。
    @Select("SELECT start_time, end_time FROM coupon_activity WHERE id = #{activityId}")
    ActivityWindow findWindow(@Param("activityId") long activityId);

    record ActivityWindow(LocalDateTime startTime, LocalDateTime endTime) {
    }
}
