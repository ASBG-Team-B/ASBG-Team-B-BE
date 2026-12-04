package com.ticketing.stock.restore;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

/**
 * 만료 스케줄러를 켜는 조건: dynamodb 모드이고 {@code ticketing.expiry.enabled=true} 일 때만.
 * (memory 모드에는 만료 대상을 찾는 GSI 가 없고, API 태스크에서는 끄기 위해)
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnExpression("'${ticketing.storage:memory}' == 'dynamodb' and ${ticketing.expiry.enabled:false}")
public @interface ExpiryEnabled {
}
