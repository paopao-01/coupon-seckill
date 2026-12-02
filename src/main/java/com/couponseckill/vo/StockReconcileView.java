package com.couponseckill.vo;

public record StockReconcileView(String activityId, int totalStock, long claimed, Integer dbRemaining,
                                 Integer redisRemaining, Long pending, String outcome) {
}
