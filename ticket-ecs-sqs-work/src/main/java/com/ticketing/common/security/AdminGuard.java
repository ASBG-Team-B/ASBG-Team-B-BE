package com.ticketing.common.security;

import com.ticketing.common.exception.BusinessException;
import com.ticketing.common.exception.ErrorCode;

/** 임시 권한 검사(X-User-Role 헤더). JWT 필터 적용 시 이 클래스만 교체한다. */
public final class AdminGuard {
    private AdminGuard() {}

    public static void requireAdmin(String role) {
        if (!"ADMIN".equals(role)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "관리자 권한이 필요합니다.");
        }
    }

    /** 만료·복구처럼 스케줄러(SERVICE)도 호출하는 내부 API용 */
    public static void requireAdminOrService(String role) {
        if (!"ADMIN".equals(role) && !"SERVICE".equals(role)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "관리자 또는 서비스 권한이 필요합니다.");
        }
    }
}