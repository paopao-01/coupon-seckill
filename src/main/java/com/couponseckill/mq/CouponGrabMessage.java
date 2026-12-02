package com.couponseckill.mq;

record CouponGrabMessage(String requestId, String activityId, String userId, long reservedAtMs) {
}
