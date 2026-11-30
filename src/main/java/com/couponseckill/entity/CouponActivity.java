package com.couponseckill.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("coupon_activity")
public class CouponActivity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private final String name;
    private final int totalStock;
    private final LocalDateTime startTime;
    private final LocalDateTime endTime;
    private final LocalDateTime createTime;

    public CouponActivity(String name, int totalStock, LocalDateTime startTime,
                          LocalDateTime endTime, LocalDateTime createTime) {
        this.name = name;
        this.totalStock = totalStock;
        this.startTime = startTime;
        this.endTime = endTime;
        this.createTime = createTime;
    }

    public Long getId() {
        return id;
    }
}
