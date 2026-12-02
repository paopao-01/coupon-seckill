package com.couponseckill.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class AdminToken {

    private final byte[] expected;

    public AdminToken(@Value("${coupon.admin-token}") String token) {
        if (token.isBlank()) {
            throw new IllegalArgumentException("COUPON_ADMIN_TOKEN must be configured");
        }
        expected = token.getBytes(StandardCharsets.UTF_8);
    }

    public void verify(String suppliedToken) {
        // 本机管理入口使用时序安全的字节比较校验令牌。
        if (suppliedToken == null || !MessageDigest.isEqual(expected, suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_FORBIDDEN", "管理令牌无效或缺失");
        }
    }
}
