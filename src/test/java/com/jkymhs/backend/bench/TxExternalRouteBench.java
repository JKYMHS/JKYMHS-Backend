package com.jkymhs.backend.bench;

import com.jayway.jsonpath.JsonPath;
import com.jkymhs.backend.domain.recommendation.RecommendationTestSupport;
import com.jkymhs.backend.domain.user.entity.User;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 이슈 03: 추천 저장이 트랜잭션 안에서 외부 경로 API(ODsay·카카오모빌리티)를 기다리며 DB 커넥션을 붙잡는지 잰다.
 *
 * 경로 API는 StubHttpServer가 4초 늦게 응답한다. 추천 결과를 미리 만들어 두고, 식사 칸에 멀리 떨어진 음식점(6km)을 골라
 * 저장하게 해서 걷기·캐시로 끝나지 않는 구간(장소→음식점, 음식점→다음 장소)이 생기게 한다.
 * 저장 N건을 동시에 보내면서 읽기 API(장소 목록)를 4개 스레드로 계속 부르고, Hikari 풀 상태를 100ms마다 본다.
 *
 * 조건: Hikari 풀 10개(기본), connection-timeout 3s(테스트에서만 줄임, 기본 30s), 경로 실행기 64스레드(대기열에 밀려
 * 외부 호출이 줄 서지 않게), 비동기 실행기 켬(운영과 같게), 경로 API 읽기 제한 시간 10s(4초 지연이 끝까지 오게).
 */
@Tag("bench")
class TxExternalRouteBench extends RecommendationTestSupport {

    private static final Duration DELAY = Duration.ofSeconds(4);
    private static final long FAR_RESTAURANT = 3009;
    private static final int READERS = 4;
    private static final Path OUT = Path.of("build/bench/tx-external.txt");
    private static final String ODSAY = """
            {"result":{"path":[{"info":{"totalTime":35,"totalDistance":6500},
             "subPath":[{"trafficType":1,"lane":[{"name":"수도권 2호선"}]}]}]}}""";
    private static final String KAKAO = """
            {"routes":[{"result_code":0,"summary":{"duration":1500,"distance":6800},"sections":[]}]}""";

    private static final StubHttpServer STUB = startStub();
    static final List<Long> USAGES = new CopyOnWriteArrayList<>();
    static final AtomicInteger TIMEOUTS = new AtomicInteger();

    @Autowired
    private DataSource dataSource;

    private final List<String> lines = new ArrayList<>();

    @DynamicPropertySource
    static void stubProperties(DynamicPropertyRegistry registry) {
        registry.add("odsay.base-url", STUB::baseUrl);
        registry.add("odsay.api-key", () -> "bench");
        registry.add("odsay.timeout", () -> "10s");
        registry.add("kakao-mobility.base-url", STUB::baseUrl);
        registry.add("kakao-mobility.rest-api-key", () -> "bench");
        registry.add("kakao-mobility.timeout", () -> "10s");
        registry.add("route.executor.core-size", () -> 64);
        registry.add("route.executor.max-size", () -> 64);
        registry.add("async.enabled", () -> true);
        registry.add("spring.datasource.hikari.connection-timeout", () -> 3000);
    }

    /** 커넥션을 빌려서 돌려줄 때까지의 시간(보유 시간)과 커넥션 대기 타임아웃 수를 Hikari에서 직접 받는다 */
    @TestConfiguration
    static class PoolUsageConfig {
        @Bean
        static BeanPostProcessor hikariUsageTracker() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof HikariDataSource hikari) {
                        hikari.setMetricsTrackerFactory((poolName, stats) -> new IMetricsTracker() {
                            @Override
                            public void recordConnectionUsageMillis(long elapsedBorrowedMillis) {
                                USAGES.add(elapsedBorrowedMillis);
                            }

                            @Override
                            public void recordConnectionTimeout() {
                                TIMEOUTS.incrementAndGet();
                            }
                        });
                    }
                    return bean;
                }
            };
        }
    }

    private static StubHttpServer startStub() {
        try {
            return new StubHttpServer().respond(path -> StubHttpServer.Reply.json(
                    path.contains("searchPubTransPathT") ? ODSAY : KAKAO));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Test
    void run() throws Exception {
        loadSeoulPlaces();
        load(restaurant(FAR_RESTAURANT, "먼 식당", 37.5200, 127.0300));
        User user = saveUser("bench03@example.com");
        String token = token(user);

        STUB.delay(Duration.ZERO);
        long requestId = recommendAndWait(token);
        STUB.delay(DELAY);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();

        lines.add("# 조건: 경로 API 지연 " + DELAY.toSeconds() + "s, Hikari max=10 connection-timeout=3s, 읽기 스레드 "
                + READERS + "개(GET /api/contents?tab=place 반복), 저장 1건당 외부 구간 2개(ODsay+카카오 각 1회)");
        lines.add(String.join("\t", "N", "saveOk", "saveFail", "saveP50ms", "saveMaxMs", "maxActive", "maxPending",
                "hikariTimeouts", "readCount", "readFail", "readP95ms", "readMaxMs", "maxConnHoldMs", "externalCalls"));

        round(1, false, token, requestId, pool);
        round(10, true, token, requestId, pool);
        round(20, true, token, requestId, pool);

        Files.createDirectories(OUT.getParent());
        Files.write(OUT, lines);
        lines.forEach(l -> System.out.println("[bench-03] " + l));
    }

    private void round(int saves, boolean withReaders, String token, long requestId, HikariPoolMXBean pool)
            throws Exception {
        Set<String> routeKeys = redisTemplate.keys("route:*");
        if (!routeKeys.isEmpty()) {
            redisTemplate.delete(routeKeys);
        }
        waitIdle(pool);
        STUB.resetCalls();
        USAGES.clear();
        TIMEOUTS.set(0);
        long plansBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM plans WHERE source = 'AI'", Long.class);

        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger maxPending = new AtomicInteger();
        ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> {
            maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
            maxPending.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
        }, 0, 100, TimeUnit.MILLISECONDS);

        AtomicBoolean running = new AtomicBoolean(true);
        List<Double> readMs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger readFail = new AtomicInteger();
        ExecutorService readers = Executors.newFixedThreadPool(READERS);
        if (withReaders) {
            for (int r = 0; r < READERS; r++) {
                readers.submit(() -> {
                    while (running.get()) {
                        long start = System.nanoTime();
                        boolean ok;
                        try {
                            int status = mockMvc.perform(auth(get("/api/contents").param("tab", "place"), token))
                                    .andReturn().getResponse().getStatus();
                            ok = status >= 200 && status < 300;
                        } catch (Exception e) {
                            ok = false;
                        }
                        readMs.add((System.nanoTime() - start) / 1_000_000.0);
                        if (!ok) {
                            readFail.incrementAndGet();
                        }
                    }
                });
            }
        }

        String body = """
                {"courseId": "c1", "target": {"newTrip": {}},
                 "mealSelections": [{"dayNumber": 1, "mealType": "LUNCH", "contentId": %d}]}
                """.formatted(FAR_RESTAURANT);
        ExecutorService savers = Executors.newFixedThreadPool(saves);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<double[]>> results = new ArrayList<>();
        for (int i = 0; i < saves; i++) {
            results.add(savers.submit(() -> {
                go.await();
                long start = System.nanoTime();
                int status;
                try {
                    status = mockMvc.perform(json(post("/api/recommendations/{id}/save", requestId), token, body))
                            .andReturn().getResponse().getStatus();
                } catch (Exception e) {
                    status = 500;
                }
                return new double[]{status, (System.nanoTime() - start) / 1_000_000.0};
            }));
        }
        go.countDown();
        int ok = 0;
        List<Double> saveMs = new ArrayList<>();
        for (Future<double[]> f : results) {
            double[] r = f.get(120, TimeUnit.SECONDS);
            if (r[0] == 201) {
                ok++;
            }
            saveMs.add(r[1]);
        }
        running.set(false);
        readers.shutdown();
        readers.awaitTermination(60, TimeUnit.SECONDS);
        savers.shutdown();
        sampler.shutdownNow();

        long plansAfter = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM plans WHERE source = 'AI'", Long.class);
        assertThat(plansAfter - plansBefore).as("성공한 저장 수만큼 일정안이 생긴다").isEqualTo(ok);
        assertThat(USAGES).as("Hikari 보유 시간 기록").isNotEmpty();
        if (saves == 1) {
            assertThat(ok).isEqualTo(1);
            assertThat(STUB.calls()).as("외부 경로 API를 실제로 불렀다").isEqualTo(4);
            assertFarRestaurantRoute();
        }

        Collections.sort(saveMs);
        List<Double> reads = new ArrayList<>(readMs);
        Collections.sort(reads);
        long maxHold = USAGES.stream().mapToLong(Long::longValue).max().orElse(0);
        lines.add(String.join("\t", String.valueOf(saves), String.valueOf(ok), String.valueOf(saves - ok),
                fmt(saveMs.get(saveMs.size() / 2)), fmt(saveMs.getLast()), String.valueOf(maxActive.get()),
                String.valueOf(maxPending.get()), String.valueOf(TIMEOUTS.get()), String.valueOf(reads.size()),
                String.valueOf(readFail.get()), reads.isEmpty() ? "-" : fmt(percentile(reads, 0.95)),
                reads.isEmpty() ? "-" : fmt(reads.getLast()), String.valueOf(maxHold), String.valueOf(STUB.calls())));
    }

    /** 저장된 음식점 항목의 이동이 외부 API 결과(어림값 아님)로 채워졌는지 */
    private void assertFarRestaurantRoute() {
        List<String> modes = jdbcTemplate.queryForList("""
                SELECT transport_mode FROM plan_items WHERE content_id = ? ORDER BY id DESC LIMIT 1""",
                String.class, FAR_RESTAURANT);
        assertThat(modes).singleElement().isIn("TRANSIT", "TAXI");
    }

    private long recommendAndWait(String token) throws Exception {
        long requestId = recommend(token, body());
        for (int i = 0; i < 200; i++) {
            MvcResult result = mockMvc.perform(auth(get("/api/recommendations/{id}", requestId), token)).andReturn();
            String status = JsonPath.read(result.getResponse().getContentAsString(), "$.status");
            if (!"PENDING".equals(status)) {
                assertThat(status).isIn("DONE", "FALLBACK");
                return requestId;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("추천이 끝나지 않음");
    }

    private static void waitIdle(HikariPoolMXBean pool) throws InterruptedException {
        for (int i = 0; i < 100 && pool.getActiveConnections() > 0; i++) {
            Thread.sleep(100);
        }
    }

    private static double percentile(List<Double> sorted, double p) {
        return sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
    }

    private static String fmt(double v) {
        return String.format("%.0f", v);
    }
}
