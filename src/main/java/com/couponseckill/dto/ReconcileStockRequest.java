package com.couponseckill.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record ReconcileStockRequest(@NotNull @Pattern(regexp = "[1-9][0-9]{0,18}") String activityId, boolean repair) {
}
