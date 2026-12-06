package com.jkymhs.backend.global.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class CorsEmptyWarningTest {

    private final SecurityConfig config = new SecurityConfig();

    @Test
    @DisplayName("허용 주소가 비어 있으면 경고를 남기고 서버는 계속 뜬다")
    void warnsWhenEmpty(CapturedOutput output) {
        config.corsConfigurationSource(new CorsProperties(List.of()));

        assertThat(output).contains("CORS_ALLOWED_ORIGINS", "403");
    }

    @Test
    @DisplayName("허용 주소가 있으면 경고하지 않는다")
    void noWarningWhenSet(CapturedOutput output) {
        config.corsConfigurationSource(new CorsProperties(List.of("https://whereto.app")));

        assertThat(output).doesNotContain("CORS_ALLOWED_ORIGINS");
    }
}
