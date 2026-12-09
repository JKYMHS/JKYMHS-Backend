package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.recommendation.RecommendationTestSupport;
import com.jkymhs.backend.domain.recommendation.client.ai.AiClientConfig;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseClient;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseResponse;
import com.jkymhs.backend.domain.recommendation.client.ai.AiProperties;
import com.jkymhs.backend.domain.recommendation.client.ai.MockAiCourseClient;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationStatus;
import com.jkymhs.backend.domain.recommendation.service.RecommendationProperties;
import com.jkymhs.backend.domain.user.entity.User;
import com.jkymhs.backend.global.config.ExecutorFactory;
import com.jkymhs.backend.support.MutableClock;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 이슈 06 (A6): AI 추천이 약속한 시간(약 30초)을 넘기는지 잰다.
 *
 * 실제 AI 대신 StubHttpServer를 HttpAiCourseClient(운영과 같은 설정 바인딩, 기본 타임아웃)에 물리고,
 * 운영과 같은 크기의 추천 실행기(recommendation.executor 기본값)에 요청 20개를 한꺼번에 넣는다.
 * 요청 행의 requestedAt을 넣은 순간부터 작업이 끝날 때(DONE/FALLBACK 확정)까지를 잰다.
 * 시계는 고정 시계 대신 2026-11-09 10:00 KST에서 실제로 흐르는 시계를 worker에 꽂는다 (마감 계산이 실제 시간을 따르게).
 */
@Tag("bench")
class AiDeadlineBench extends RecommendationTestSupport {

    private static final int CONCURRENT = 20;
    private static final long PROMISE_MS = 30_000;
    private static final Path OUT = Path.of("build/bench/ai-deadline.txt");

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private RecommendationProperties properties;

    private final List<String> lines = new ArrayList<>();

    @Test
    void run() throws Exception {
        loadSeoulPlaces();
        User user = saveUser("bench-ai@example.com");
        Object originalAi = ReflectionTestUtils.getField(worker, "aiCourseClient");
        Object originalClock = ReflectionTestUtils.getField(worker, "clock");

        // 정상 응답 본문: mock AI가 이 데이터로 만든 코스를 그대로 JSON으로 돌려준다
        AtomicReference<AiCourseResponse> captured = new AtomicReference<>();
        MockAiCourseClient mock = new MockAiCourseClient();
        ReflectionTestUtils.setField(worker, "aiCourseClient", (AiCourseClient) request -> {
            AiCourseResponse response = mock.compose(request);
            captured.set(response);
            return response;
        });
        long probe = insertRequest(user.getId(), RecommendationStatus.PENDING, LocalDateTime.now(clock)).getId();
        worker.run(probe);
        assertThat(statusOf(probe)).isEqualTo("DONE");
        String valid = jsonMapper.writeValueAsString(captured.get());
        String invalid = jsonMapper.writeValueAsString(withUnknownId(captured.get()));

        Instant start = MutableClock.DEFAULT_NOW.atZone(MutableClock.KST).toInstant();
        Clock ticking = Clock.offset(Clock.system(MutableClock.KST), Duration.between(Instant.now(), start));

        RecommendationProperties.Executor pool = properties.executor();
        line("# 이슈 06 AI 마감 측정  (동시 요청 %d개, 추천 실행기 core=%d max=%d queue=%d, 마감 설정 %s)",
                CONCURRENT, pool.coreSize(), pool.maxSize(), pool.queueCapacity(), properties.deadline());
        try (StubHttpServer stub = new StubHttpServer()) {
            AiProperties aiProperties = new Binder(new MapConfigurationPropertySource(Map.of(
                    "ai.provider", "http", "ai.base-url", stub.baseUrl())))
                    .bind("ai", AiProperties.class).get();
            line("# AI 클라이언트 설정: %s", aiProperties.toString().replaceAll("apiKey=[^,]*", "apiKey=-"));
            ReflectionTestUtils.setField(worker, "aiCourseClient", new AiClientConfig().httpAiCourseClient(aiProperties));
            ReflectionTestUtils.setField(worker, "clock", ticking);

            scenario("a) AI 19초 지연 + 정상 응답", user, ticking, stub.delay(Duration.ofSeconds(19))
                    .respond(path -> StubHttpServer.Reply.json(valid)));
            scenario("b) AI 12초 지연 + 규칙 위반 응답 (재요청 유도)", user, ticking, stub.delay(Duration.ofSeconds(12))
                    .respond(path -> StubHttpServer.Reply.json(invalid)));
            scenario("c) AI 즉시 500", user, ticking, stub.delay(Duration.ZERO)
                    .respond(path -> StubHttpServer.Reply.error(500)));
        } finally {
            ReflectionTestUtils.setField(worker, "aiCourseClient", originalAi);
            ReflectionTestUtils.setField(worker, "clock", originalClock);
            Files.createDirectories(OUT.getParent());
            Files.write(OUT, lines);
        }
    }

    private void scenario(String name, User user, Clock ticking, StubHttpServer stub) throws Exception {
        stub.resetCalls();
        RecommendationProperties.Executor config = properties.executor();
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) new ExecutorFactory(true)
                .create("recommendation", config.coreSize(), config.maxSize(), config.queueCapacity());
        executor.initialize();
        long[] ids = new long[CONCURRENT];
        long[] waitMs = new long[CONCURRENT];
        long[] totalMs = new long[CONCURRENT];
        CountDownLatch done = new CountDownLatch(CONCURRENT);
        try {
            for (int i = 0; i < CONCURRENT; i++) {
                int n = i;
                // 접수: 행을 넣고 곧바로 실행기에 넘긴다 (RecommendationService.submit → dispatch와 같은 순서)
                ids[n] = insertRequest(user.getId(), RecommendationStatus.PENDING, LocalDateTime.now(ticking)).getId();
                long accepted = System.nanoTime();
                executor.execute(() -> {
                    waitMs[n] = (System.nanoTime() - accepted) / 1_000_000;
                    try {
                        worker.run(ids[n]);
                    } finally {
                        totalMs[n] = (System.nanoTime() - accepted) / 1_000_000;
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(10, TimeUnit.MINUTES)).isTrue();
        } finally {
            executor.shutdown();
        }

        List<Long> all = new ArrayList<>();
        List<Long> fallback = new ArrayList<>();
        int doneCount = 0;
        int fallbackCount = 0;
        int other = 0;
        line("");
        line("## %s", name);
        line("순번\t실행 대기(ms)\t접수→최종(ms)\t상태");
        for (int i = 0; i < CONCURRENT; i++) {
            String status = statusOf(ids[i]);
            line("%d\t%d\t%d\t%s", i + 1, waitMs[i], totalMs[i], status);
            all.add(totalMs[i]);
            switch (status) {
                case "DONE" -> doneCount++;
                case "FALLBACK" -> {
                    fallbackCount++;
                    fallback.add(totalMs[i]);
                }
                default -> other++;
            }
        }
        long over = all.stream().filter(ms -> ms > PROMISE_MS).count();
        line("요약\tDONE=%d FALLBACK=%d 기타=%d", doneCount, fallbackCount, other);
        line("요약\t접수→최종 p50=%dms p95=%dms max=%dms", pct(all, 50), pct(all, 95), pct(all, 100));
        line("요약\t30초 초과 %d/%d건 (%.0f%%)", over, CONCURRENT, over * 100.0 / CONCURRENT);
        line("요약\tFALLBACK까지 p50=%s p95=%s max=%s", pctOrDash(fallback, 50), pctOrDash(fallback, 95),
                pctOrDash(fallback, 100));
        line("요약\tAI 호출 수 %d", stub.calls());
        line("요약\t실행 대기 max=%dms", Arrays.stream(waitMs).max().orElse(0));
    }

    private static long pct(List<Long> values, int p) {
        List<Long> sorted = values.stream().sorted().toList();
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, rank - 1));
    }

    private static String pctOrDash(List<Long> values, int p) {
        return values.isEmpty() ? "-" : pct(values, p) + "ms";
    }

    private void line(String format, Object... args) {
        String line = args.length == 0 ? format : format.formatted(args);
        System.out.println(line);
        lines.add(line);
    }

    // 첫 코스 첫날 첫 장소를 후보에 없는 id로 바꾼다 (검증기가 위반으로 보고 다시 요청하게)
    private static AiCourseResponse withUnknownId(AiCourseResponse response) {
        List<AiCourseResponse.Course> courses = new ArrayList<>(response.courses());
        AiCourseResponse.Course first = courses.getFirst();
        List<AiCourseResponse.Day> days = new ArrayList<>(first.days());
        List<AiCourseResponse.Item> items = new ArrayList<>(days.getFirst().items());
        items.set(0, new AiCourseResponse.Item(999999L, 60, "없는 장소"));
        days.set(0, new AiCourseResponse.Day(days.getFirst().dayNumber(), items));
        courses.set(0, new AiCourseResponse.Course(first.title(), first.summary(), days));
        return new AiCourseResponse(courses);
    }
}
