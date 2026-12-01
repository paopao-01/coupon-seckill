package com.couponseckill.controller;

import com.couponseckill.common.ApiResponse;
import com.couponseckill.dto.GrabCouponRequest;
import com.couponseckill.service.CouponGrabService;
import com.couponseckill.vo.CouponGrabView;
import jakarta.validation.Valid;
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
    public ApiResponse<CouponGrabView> grab(@Valid @RequestBody GrabCouponRequest request) {
        return new ApiResponse<>("OK", "领取成功", couponGrabService.grab(request));
    }
}
