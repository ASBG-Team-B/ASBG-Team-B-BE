package com.ticketing.stock.admin;

import com.ticketing.stock.StockInventoryService;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 재고 등록 요청.
 *
 * @param ticketItemId  티켓 ID. 샤드 키가 "{ticketItemId}#{n}" 이라 '#' 은 쓸 수 없음
 * @param totalQuantity 총 재고 (필수, 0 이상). 빠뜨리면 400 — int 였다면 0 으로 채워져 재고 0장으로 등록되고
 *                      재등록(409)도 막혀 되돌릴 수 없으므로 Integer + @NotNull 로 받음
 * @param shardCount    샤드 수 (1~99). 안 주면 1
 */
public record StockRegisterRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "[^#]+") String ticketItemId,
        @NotNull @Min(0) @Max(1_000_000) Integer totalQuantity,
        @Min(1) @Max(StockInventoryService.MAX_SHARDS) Integer shardCount) {

    public int shardCountOrDefault() {
        return shardCount == null ? 1 : shardCount;
    }
}
