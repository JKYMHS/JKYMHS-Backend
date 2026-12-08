package com.jkymhs.backend.domain.recommendation.client.ai;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

@Slf4j
public class HttpAiCourseClient implements AiCourseClient {
    static final String PATH = "/v1/courses";

    private final RestClient restClient;
    private final Duration maxTimeout;
    // 호출마다 응답 대기 시간을 줄일 때 같은 연결 풀을 쓰려고 둔다. 없으면(테스트) 기본 대기 시간으로만 부른다
    private final HttpClient httpClient;

    public HttpAiCourseClient(RestClient.Builder builder, AiProperties properties) {
        this(builder, properties, null);
    }

    public HttpAiCourseClient(RestClient.Builder builder, AiProperties properties, HttpClient httpClient) {
        RestClient.Builder configured = builder.baseUrl(properties.baseUrl());
        if (properties.hasApiKey()) {
            configured.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey());
        }
        this.restClient = configured.build();
        this.maxTimeout = properties.timeout();
        this.httpClient = httpClient;
    }

    @Override
    public AiCourseResponse compose(AiCourseRequest request) {
        return call(restClient, request);
    }

    @Override
    public AiCourseResponse compose(AiCourseRequest request, Duration timeout) {
        if (httpClient == null || timeout.compareTo(maxTimeout) >= 0) {
            return call(restClient, request);
        }
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);
        return call(restClient.mutate().requestFactory(requestFactory).build(), request);
    }

    private static AiCourseResponse call(RestClient client, AiCourseRequest request) {
        try {
            AiCourseResponse response = client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(AiCourseResponse.class);
            if (response == null || response.courses() == null) {
                throw new AiCourseException("AI 응답 본문 없음");
            }
            return response;
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                throw new AiTimeoutException("AI 응답 시간 초과", e);
            }
            throw new AiCourseException("AI 서버 연결 실패: " + e.getMessage(), e);
        } catch (RestClientException e) {
            // 본문에 내부 정보가 있을 수 있어 메시지만 남김
            log.warn("AI 서버 호출 실패: {}", e.getMessage());
            throw new AiCourseException("AI 서버 호출 실패: " + e.getMessage(), e);
        }
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
