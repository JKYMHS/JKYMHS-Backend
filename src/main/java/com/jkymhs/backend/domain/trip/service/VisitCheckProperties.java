package com.jkymhs.backend.domain.trip.service;

import jakarta.validation.constraints.Min;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "visit-check")
public record VisitCheckProperties(
        @DefaultValue("0 0 10 * * *") String mailCron,
        @DefaultValue("3") @Min(1) int dismissDays,
        @DefaultValue("7") @Min(1) int mailLookbackDays,
        // 발송 중 표시가 이보다 오래되면 발송 도중 죽은 것으로 보고 다음 실행이 다시 보낸다
        @DefaultValue("30m") @DurationMin(minutes = 1) Duration mailClaimTimeout
) {
}
