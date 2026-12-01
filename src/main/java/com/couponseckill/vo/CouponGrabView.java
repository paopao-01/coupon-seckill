package com.couponseckill.vo;

/**
 * 领取结果。重复领取的 409 响应也携带已成功请求的标识与状态。
 */
public record CouponGrabView(String requestId, String status) {
}
