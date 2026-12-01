package com.couponseckill.vo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 领取结果。重复领取的 409 响应也携带已成功请求的标识与状态。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CouponGrabView(String requestId, String status, String failureReason) {

    public CouponGrabView(String requestId, String status) {
        this(requestId, status, null);
    }
}
