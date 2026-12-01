package com.ticketing.stock.admin;

import com.ticketing.stock.StockInventoryService;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 재고 등록 요청.
 *
 * @param ticketItemId  티켓 ID. 샤드 키가 "{ticketItemId}#{n}" 이라 '#' 은 쓸 수 없음
 * @param totalQuantity 총 재고 (0 이상)
 * @param shardCount    샤드 수 (1~99). 안 주면 1
 */
public record StockRegisterRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "[^#]+") String ticketItemId,
        @Min(0) @Max(1_000_000) int totalQuantity,
        @Min(1) @Max(StockInventoryService.MAX_SHARDS) Integer shardCount) {

    public int shardCountOrDefault() {
        return shardCount == null ? 1 : shardCount;
    }
}
