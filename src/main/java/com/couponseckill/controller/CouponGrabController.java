package com.couponseckill.controller;

import com.couponseckill.common.ApiResponse;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.service.CouponGrabService;
import com.couponseckill.vo.CouponGrabView;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CouponGrabController {

    private final CouponGrabService couponGrabService;

    public CouponGrabController(CouponGrabService couponGrabService) {
        this.couponGrabService = couponGrabService;
    }

    @PostMapping("/api/coupons/grab")
    public ResponseEntity<ApiResponse<CouponGrabView>> grab(@Valid @RequestBody GrabCouponRequest request) {
        CouponGrabView result = couponGrabService.grab(request);
        if ("PENDING".equals(result.status())) {
            return ResponseEntity.accepted().body(new ApiResponse<>("ACCEPTED", "请求已受理，请查询领取结果", result));
        }
        return ResponseEntity.ok(new ApiResponse<>("OK", "领取成功", result));
    }

    @GetMapping("/api/coupons/result")
    public ApiResponse<CouponGrabView> result(@Valid @ModelAttribute GrabCouponRequest request) {
        return new ApiResponse<>("OK", "查询成功", couponGrabService.result(request));
    }
}
