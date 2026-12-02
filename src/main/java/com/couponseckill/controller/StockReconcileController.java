package com.couponseckill.controller;

import com.couponseckill.common.AdminToken;
import com.couponseckill.common.ApiException;
import com.couponseckill.common.ApiResponse;
import com.couponseckill.dto.ReconcileStockRequest;
import com.couponseckill.service.CouponStockReconciliation;
import com.couponseckill.vo.StockReconcileView;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StockReconcileController {

    private final CouponStockReconciliation reconciliation;
    private final AdminToken adminToken;

    public StockReconcileController(CouponStockReconciliation reconciliation, AdminToken adminToken) {
        this.reconciliation = reconciliation;
        this.adminToken = adminToken;
    }

    @PostMapping("/api/admin/reconcile")
    public ApiResponse<StockReconcileView> reconcile(
            @RequestHeader(name = "X-Admin-Token", required = false) String suppliedToken,
            @Valid @RequestBody ReconcileStockRequest request) {
        adminToken.verify(suppliedToken);
        long activityId;
        try {
            activityId = Long.parseLong(request.activityId());
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "活动 ID 超出范围");
        }
        return new ApiResponse<>("OK", "对账完成", reconciliation.manual(activityId, request.repair()));
    }
}
