package com.couponseckill.controller;

import com.couponseckill.common.ApiException;
import com.couponseckill.common.ApiResponse;
import com.couponseckill.dto.CreateActivityRequest;
import com.couponseckill.service.ActivityService;
import com.couponseckill.vo.ActivityView;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@RestController
public class ActivityController {

    private final ActivityService activityService;
    private final byte[] adminToken;

    public ActivityController(ActivityService activityService, @Value("${coupon.admin-token}") String token) {
        if (token.isBlank()) {
            throw new IllegalArgumentException("COUPON_ADMIN_TOKEN must be configured");
        }
        this.activityService = activityService;
        this.adminToken = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/api/activities")
    public ResponseEntity<ApiResponse<ActivityView>> create(
            @RequestHeader(name = "X-Admin-Token", required = false) String suppliedToken,
            @Valid @RequestBody CreateActivityRequest request) {
        // 本机管理入口使用时序安全的字节比较校验令牌。
        if (suppliedToken == null || !MessageDigest.isEqual(adminToken,
                suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_FORBIDDEN", "管理令牌无效或缺失");
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>("OK", "活动已创建", activityService.create(request)));
    }

    @GetMapping("/api/activities")
    public ApiResponse<List<ActivityView>> list(@RequestParam(name = "limit", required = false) String limit) {
        return new ApiResponse<>("OK", "查询成功", activityService.list(parseLimit(limit)));
    }

    private static int parseLimit(String limit) {
        if (limit == null) {
            return 50;
        }
        try {
            int value = Integer.parseInt(limit);
            if (value >= 1 && value <= 100) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // 与越界参数使用相同的业务码。
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "limit 必须是 1 到 100 的整数");
    }
}
