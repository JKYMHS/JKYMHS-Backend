package com.jkymhs.backend.domain.recommendation.client.ai;

import java.time.Duration;

public interface AiCourseClient {
    AiCourseResponse compose(AiCourseRequest request);

    /**
     * timeout 안에 응답을 다 받지 못하면 AiTimeoutException. 기본 구현은 시간 제한 없이 부른다 (mock처럼 바로 끝나는 구현용).
     */
    default AiCourseResponse compose(AiCourseRequest request, Duration timeout) {
        return compose(request);
    }
}
