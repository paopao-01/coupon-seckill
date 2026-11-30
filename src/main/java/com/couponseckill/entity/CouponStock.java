package com.couponseckill.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("coupon_stock")
public class CouponStock {

    @TableId(type = IdType.INPUT)
    private final Long activityId;
    private final int remainStock;
    private final long version;

    public CouponStock(Long activityId, int remainStock) {
        this.activityId = activityId;
        this.remainStock = remainStock;
        this.version = 0;
    }
}
