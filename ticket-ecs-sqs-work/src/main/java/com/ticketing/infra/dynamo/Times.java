package com.ticketing.infra.dynamo;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * DynamoDB에 저장하는 시각 문자열.
 *
 * 항상 같은 길이(밀리초 3자리 고정)로 저장해야 문자열 비교(expires_at <= :now)가 시간 순서와 일치합니다.
 * Instant.toString() 은 밀리초가 0이면 ".000"을 생략해서 "...:00Z" 와 "...:00.123Z" 의 비교가 틀어집니다.
 */
public final class Times {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private Times() {
    }

    public static String format(Instant instant) {
        return FORMAT.format(instant);
    }

    public static String now() {
        return format(Instant.now());
    }
}
