package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.recommendation.RecommendationTestSupport;
import com.jkymhs.backend.domain.user.entity.User;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 05-B AI 추천 일일 한도(기본 10회) 동시성.
 *
 * 한 회원이 조건이 서로 다른 추천 요청 20개를 동시에 보낸다 (조건이 같으면 10초 중복 묶기에 걸려서 출발지 이름을 다르게 한다).
 * AI는 테스트 기본 mock(항상 성공 → DONE)이라 기본 코스(FALLBACK)로 끝나 횟수에서 빠지는 일이 없다.
 * 202로 받아준 수에서 한도(10)를 뺀 값이 "한도 초과 통과" 건수다. 회차마다 추천 요청 행을 비운다.
 */
@Tag("bench")
class AiDailyLimitBench extends RecommendationTestSupport {

    private static final Path OUT = Path.of("build/bench/05-ai-limit.txt");
    private static final int REQUESTS = 20;
    private static final int LIMIT = 10;
    private static final int ROUNDS = 5;

    private final List<String> lines = new ArrayList<>();

    @Test
    void run() throws Exception {
        loadSeoulPlaces();
        User user = saveUser("limit@example.com");
        String token = token(user);
        line("# 05-B AI 일일 한도 " + LIMIT + "회, 동시 요청 " + REQUESTS + "개, 회차 " + ROUNDS);

        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        int totalOver = 0;
        try {
            for (int round = 0; round < ROUNDS; round++) {
                jdbcTemplate.update("DELETE FROM recommendation_request_regions");
                jdbcTemplate.update("DELETE FROM recommendation_required_places");
                jdbcTemplate.update("DELETE FROM recommendation_requests");
                CountDownLatch ready = new CountDownLatch(REQUESTS);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int i = 0; i < REQUESTS; i++) {
                    String body = """
                            {"regionId": %d, "startDate": "%s", "endDate": "%s", "startTime": "10:00",
                             "origin": {"name": "출발지 %d", "address": "서울", "lat": %s, "lng": %s},
                             "companion": "friends"}
                            """.formatted(seoulId, TODAY, TODAY.plusDays(1), i, ORIGIN_LAT, ORIGIN_LNG);
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return mockMvc.perform(json(post("/api/recommendations"), token, body)).andReturn()
                                .getResponse().getStatus();
                    }));
                }
                ready.await();
                long start = System.nanoTime();
                go.countDown();
                Map<Integer, Integer> byStatus = new TreeMap<>();
                for (Future<Integer> f : futures) {
                    byStatus.merge(f.get(), 1, Integer::sum);
                }
                double ms = (System.nanoTime() - start) / 1_000_000.0;
                int accepted = byStatus.getOrDefault(202, 0);
                int over = Math.max(0, accepted - LIMIT);
                totalOver += over;
                Map<String, Integer> rows = new TreeMap<>();
                jdbcTemplate.query("SELECT status, COUNT(*) FROM recommendation_requests GROUP BY status",
                        rs -> {
                            rows.put(rs.getString(1), rs.getInt(2));
                        });
                line(String.format("round=%d http=%s accepted=%d overLimit=%d dbRows=%s timeMs=%.0f",
                        round, byStatus, accepted, over, rows, ms));
            }
        } finally {
            pool.shutdownNow();
        }
        line("total overLimit=" + totalOver + " (" + ROUNDS + " rounds)");
        write();
    }

    private void line(String line) {
        System.out.println("[bench05] " + line);
        lines.add(line);
    }

    private void write() {
        try {
            Files.createDirectories(OUT.getParent());
            Files.write(OUT, lines, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
