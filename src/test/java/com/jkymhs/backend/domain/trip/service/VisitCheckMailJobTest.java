package com.jkymhs.backend.domain.trip.service;

import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.support.MutableClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 메일 서버만 가짜(JavaMailSender 목)로 바꾼다. 배치는 @Scheduled를 기다리지 않고 run()을 직접 부른다.
 */
class VisitCheckMailJobTest extends TripApiTestSupport {

    @MockitoBean
    private JavaMailSender mailSender;

    @Autowired
    private VisitCheckMailJob job;

    @Test
    @DisplayName("행동 데이터·이메일 알림에 모두 동의한 회원의 끝난 여행에만 한 번 보내고, 실행 기록을 남긴다")
    void sendOnceToConsentedUsers() throws Exception {
        long agreed = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        endedTripOf("nomail@example.com", ConsentType.BEHAVIOR_DATA);
        endedTripOf("nobehavior@example.com", ConsentType.EMAIL_NOTIFICATION);

        VisitCheckMailResult result = job.run();

        assertThat(result).isEqualTo(new VisitCheckMailResult(1, 0));
        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        SimpleMailMessage mail = captor.getValue();
        assertThat(mail.getTo()).containsExactly("agreed@example.com");
        assertThat(mail.getSubject()).isEqualTo("[어디 갈래] 지난 여행, 다녀오셨나요?");
        assertThat(mail.getText()).contains("http://localhost:3000/trips/" + agreed + "?visitCheck=1");
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_sent_at IS NOT NULL FROM trips WHERE id = ?",
                Boolean.class, agreed)).isTrue();
        assertThat(jdbcTemplate.queryForMap("SELECT status, processed_count FROM batch_job_logs WHERE job_name = 'VISIT_CHECK_MAIL'"))
                .containsEntry("status", "SUCCESS").containsEntry("processed_count", 1);

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(0, 0));
        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("배치 두 개가 동시에 돌아도 여행 하나에 메일은 한 번만 간다 (조건부 UPDATE로 선점)")
    void concurrentRunsSendOnce() throws Exception {
        for (int i = 0; i < 5; i++) {
            endedTripOf("agreed" + i + "@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<VisitCheckMailResult> first = pool.submit(() -> {
                go.await();
                return job.run();
            });
            Future<VisitCheckMailResult> second = pool.submit(() -> {
                go.await();
                return job.run();
            });
            go.countDown();
            assertThat(first.get().sent() + second.get().sent()).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
        verify(mailSender, times(5)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("SMTP가 실패하면 PARTIAL로 남기고 보냄 표시를 하지 않아서 다음 실행에서 다시 보낸다")
    void mailFailure() throws Exception {
        long tripId = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        doThrow(new MailSendException("SMTP down")).when(mailSender).send(any(SimpleMailMessage.class));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(0, 1));
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_sent_at FROM trips WHERE id = ?", Object.class, tripId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_claimed_at FROM trips WHERE id = ?", Object.class, tripId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM batch_job_logs", String.class)).isEqualTo("PARTIAL");
    }

    @Test
    @DisplayName("보내고 나면 발송 중 표시를 지우고 보낸 시각을 남긴다")
    void markSentClearsClaim() throws Exception {
        long tripId = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(1, 0));

        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_claimed_at FROM trips WHERE id = ?", Object.class, tripId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_sent_at FROM trips WHERE id = ?", Timestamp.class, tripId))
                .isEqualTo(Timestamp.valueOf(MutableClock.DEFAULT_NOW));
    }

    @Test
    @DisplayName("다른 실행이 방금 발송 중으로 표시한 여행은 건너뛴다")
    void skipFreshClaim() throws Exception {
        long tripId = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        claimedAt(tripId, MutableClock.DEFAULT_NOW.minusMinutes(5));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(0, 0));
        verify(mailSender, times(0)).send(any(SimpleMailMessage.class));
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_claimed_at FROM trips WHERE id = ?", Timestamp.class, tripId))
                .isEqualTo(Timestamp.valueOf(MutableClock.DEFAULT_NOW.minusMinutes(5)));
    }

    @Test
    @DisplayName("발송 중 표시가 정확히 30분이면 아직 건너뛴다 (30분을 넘어야 다시 보낸다)")
    void claimTimeoutBoundary() throws Exception {
        long tripId = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        claimedAt(tripId, MutableClock.DEFAULT_NOW.minusMinutes(30));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(0, 0));
        verify(mailSender, times(0)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("발송 도중 멈춘 여행은 7일 조회 범위를 지나도 다음 실행에서 다시 보낸다")
    void resendStaleClaimOutsideLookback() throws Exception {
        load(place(101L, "경복궁", 37.5796, 126.9770));
        String token = token(saveUser("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION));
        long[] old = createTrip(token, "오래된 여행", LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 21));
        savePlan(token, old[0], old[1], 0, items(item(null, 101L, 1, 1))).andExpect(status().isOk());
        claimedAt(old[0], MutableClock.DEFAULT_NOW.minusDays(1));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(1, 0));
        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("발송 중 표시가 30분 넘게 남아 있으면 발송 도중 멈춘 것으로 보고 다시 보낸다")
    void resendStaleClaim() throws Exception {
        long tripId = endedTripOf("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);
        claimedAt(tripId, MutableClock.DEFAULT_NOW.minusMinutes(31));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(1, 0));
        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_claimed_at FROM trips WHERE id = ?", Object.class, tripId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT visit_email_sent_at IS NOT NULL FROM trips WHERE id = ?",
                Boolean.class, tripId)).isTrue();
    }

    private void claimedAt(long tripId, LocalDateTime at) {
        // Hibernate와 같은 방식(Timestamp)으로 넣어야 JVM 시간대가 달라도 같은 값이 된다
        jdbcTemplate.update("UPDATE trips SET visit_email_claimed_at = ? WHERE id = ?", Timestamp.valueOf(at), tripId);
    }

    @Test
    @DisplayName("끝난 지 7일이 넘은 여행과 장소가 없는 확정안은 보내지 않는다")
    void skipOldAndEmpty() throws Exception {
        load(place(101L, "경복궁", 37.5796, 126.9770));
        String token = token(saveUser("agreed@example.com", ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION));
        long[] old = createTrip(token, "오래된 여행", LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 21));
        savePlan(token, old[0], old[1], 0, items(item(null, 101L, 1, 1))).andExpect(status().isOk());
        createTrip(token, "빈 여행", LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 8));

        assertThat(job.run()).isEqualTo(new VisitCheckMailResult(0, 0));
    }

    private long endedTripOf(String email, ConsentType... consents) throws Exception {
        if (jdbcTemplate.queryForObject("SELECT COUNT(*) FROM contents WHERE id = 101", Long.class) == 0) {
            load(place(101L, "경복궁", 37.5796, 126.9770));
        }
        String token = token(saveUser(email, consents));
        long[] ids = createTrip(token, "지난 여행", LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 8));
        savePlan(token, ids[0], ids[1], 0, items(item(null, 101L, 1, 1))).andExpect(status().isOk());
        return ids[0];
    }
}
