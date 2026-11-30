package com.couponseckill.common;

public record ApiResponse<T>(String code, String message, T data) {
}
