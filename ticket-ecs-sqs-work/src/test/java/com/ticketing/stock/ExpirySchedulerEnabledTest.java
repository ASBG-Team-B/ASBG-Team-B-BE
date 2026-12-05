package com.ticketing.stock;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.stock.restore.ExpiryScheduler;
import com.ticketing.stock.restore.ExpirySchedulingConfig;

/**
 * 워커 태스크처럼 ticketing.expiry.enabled=true 로 띄우면 스케줄러가 켜지는지.
 * 테스트 중에 실제로 돌지 않도록 첫 실행을 1시간 뒤로 미룸.
 */
@TestPropertySource(properties = {
        "ticketing.expiry.enabled=true",
        "ticketing.expiry.initial-delay=PT1H"
})
class ExpirySchedulerEnabledTest extends DynamoTestBase {

    @Autowired
    ApplicationContext context;

    @Test
    void enabled_true_이면_스케줄러와_스케줄링_설정이_켜진다() {
        assertThat(context.getBeansOfType(ExpiryScheduler.class)).hasSize(1);
        assertThat(context.getBeansOfType(ExpirySchedulingConfig.class)).hasSize(1);
    }
}
