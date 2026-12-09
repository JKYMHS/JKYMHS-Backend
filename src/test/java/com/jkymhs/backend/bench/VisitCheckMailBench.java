package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.domain.trip.service.VisitCheckMailJob;
import com.jkymhs.backend.domain.trip.service.VisitCheckMailResult;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 05-A 방문 확인 메일 배치: 중복 발송 수와 여행당 SQL 수.
 *
 * 발송 대상 여행 100건(회원 100명, 각 1건)을 만들고 메일 서버는 목(발송 1건에 5ms, 받는 사람별 호출 수 기록)으로 바꾼다.
 * 1) 잡 1개 단독 실행: Hibernate 통계로 SQL 문장 수를 센다 (잡 실행 기록 4문장 포함)
 * 2) 잡 2개 동시 실행(스케줄러 두 인스턴스 가정): 실제 발송 수, 중복 발송 수(같은 여행에 2번 이상), SQL 수, 총 시간
 * 회차마다 visit_email_sent_at을 비워서 같은 100건으로 다시 잰다.
 */
@Tag("bench")
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class VisitCheckMailBench extends TripApiTestSupport {

    private static final Path OUT = Path.of("build/bench/05-mail.txt");
    private static final int TRIPS = 100;
    private static final int ROUNDS = 5;
    private static final long SMTP_MILLIS = 5;

    @MockitoBean
    private JavaMailSender mailSender;

    @Autowired
    private VisitCheckMailJob job;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private final Map<String, AtomicInteger> sentTo = new ConcurrentHashMap<>();
    private final List<String> lines = new ArrayList<>();

    @Test
    void run() throws Exception {
        doAnswer(invocation -> {
            Thread.sleep(SMTP_MILLIS);
            SimpleMailMessage message = invocation.getArgument(0);
            sentTo.computeIfAbsent(message.getTo()[0], k -> new AtomicInteger()).incrementAndGet();
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));

        load(place(101L, "경복궁", 37.5796, 126.9770));
        for (int i = 0; i < TRIPS; i++) {
            String token = token(saveUser("mail" + i + "@example.com", ConsentType.BEHAVIOR_DATA,
                    ConsentType.EMAIL_NOTIFICATION));
            long[] ids = createTrip(token, "지난 여행", LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 8));
            savePlan(token, ids[0], ids[1], 0, items(item(null, 101L, 1, 1))).andExpect(status().isOk());
        }
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        line("# 05-A 방문 확인 메일: 대상 여행 " + TRIPS + "건, SMTP 목 " + SMTP_MILLIS + "ms/건, 회차 " + ROUNDS);

        // 1) 단독 실행 (워밍업 1회 + 측정)
        for (int round = -1; round < ROUNDS; round++) {
            reset();
            stats.clear();
            long start = System.nanoTime();
            VisitCheckMailResult result = job.run();
            double ms = (System.nanoTime() - start) / 1_000_000.0;
            long sql = stats.getPrepareStatementCount();
            if (round >= 0) {
                line(String.format("single round=%d sent=%d failed=%d mails=%d sql=%d sqlPerTrip=%.2f timeMs=%.0f",
                        round, result.sent(), result.failed(), totalMails(), sql, sql / (double) TRIPS, ms));
            }
        }

        // 2) 잡 2개 동시 실행
        double[] times = new double[ROUNDS];
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                reset();
                stats.clear();
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<VisitCheckMailResult>> futures = new ArrayList<>();
                for (int j = 0; j < 2; j++) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return job.run();
                    }));
                }
                ready.await();
                long start = System.nanoTime();
                go.countDown();
                int sent = 0;
                for (Future<VisitCheckMailResult> f : futures) {
                    sent += f.get().sent();
                }
                double ms = (System.nanoTime() - start) / 1_000_000.0;
                times[round] = ms;
                int mails = totalMails();
                int duplicated = (int) sentTo.values().stream().filter(c -> c.get() > 1).count();
                long sql = stats.getPrepareStatementCount();
                line(String.format("concurrent2 round=%d jobSent=%d mails=%d distinctTrips=%d duplicateMails=%d "
                                + "tripsMailedTwice=%d sql=%d timeMs=%.0f",
                        round, sent, mails, sentTo.size(), mails - sentTo.size(), duplicated, sql, ms));
                assertThat(sentTo.size()).isEqualTo(TRIPS);
            }
        } finally {
            pool.shutdownNow();
        }
        double[] sorted = times.clone();
        Arrays.sort(sorted);
        line(String.format("concurrent2 median timeMs=%.0f (min %.0f, max %.0f)", sorted[ROUNDS / 2], sorted[0],
                sorted[ROUNDS - 1]));
        write();
    }

    private void reset() {
        jdbcTemplate.update("UPDATE trips SET visit_email_sent_at = NULL, visit_email_claimed_at = NULL");
        jdbcTemplate.update("DELETE FROM batch_job_logs");
        sentTo.clear();
    }

    private int totalMails() {
        return sentTo.values().stream().mapToInt(AtomicInteger::get).sum();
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
