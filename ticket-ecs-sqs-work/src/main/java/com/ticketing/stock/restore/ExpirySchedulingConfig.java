package com.ticketing.stock.restore;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 만료 스케줄러가 켜질 때만 스프링 스케줄링을 켭니다.
 * (조건이 꺼져 있으면 앱 전체에 @Scheduled 실행이 생기지 않음)
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ExpiryEnabled
public class ExpirySchedulingConfig {
}
