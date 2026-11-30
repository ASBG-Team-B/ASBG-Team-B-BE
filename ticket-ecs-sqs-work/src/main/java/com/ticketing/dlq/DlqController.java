package com.ticketing.dlq;

import com.ticketing.common.response.ApiResponse;
import com.ticketing.common.security.AdminGuard;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/queue/dlq/reservations")
@RequiredArgsConstructor
public class DlqController {

    private final DlqService dlqService;

    @GetMapping
    public ApiResponse<List<DlqEvent>> list(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestParam(value = "status", required = false) DlqStatus status) {
        AdminGuard.requireAdmin(role);
        return ApiResponse.ok(dlqService.list(status));
    }

    @PostMapping("/{dlqId}/retry")
    public ApiResponse<DlqEvent> retry(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestHeader(value = "X-User-Id", required = false, defaultValue = "admin") String actor,
            @PathVariable long dlqId) {
        AdminGuard.requireAdmin(role);
        return ApiResponse.ok(dlqService.retry(dlqId, actor));
    }

    @DeleteMapping("/{dlqId}")
    public ApiResponse<DlqEvent> discard(
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestHeader(value = "X-User-Id", required = false, defaultValue = "admin") String actor,
            @PathVariable long dlqId) {
        AdminGuard.requireAdmin(role);
        return ApiResponse.ok(dlqService.discard(dlqId, actor));
    }
}