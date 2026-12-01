package com.couponseckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.couponseckill.entity.CouponStock;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface CouponStockMapper extends BaseMapper<CouponStock> {

    @Select("SELECT remain_stock FROM coupon_stock WHERE activity_id = #{activityId}")
    Integer findRemainingStock(@Param("activityId") long activityId);

    @Update("""
            UPDATE coupon_stock
            SET remain_stock = #{remainingStock}, version = version + 1
            WHERE activity_id = #{activityId}
            """)
    int writeBaselineStock(@Param("activityId") long activityId, @Param("remainingStock") int remainingStock);
}
