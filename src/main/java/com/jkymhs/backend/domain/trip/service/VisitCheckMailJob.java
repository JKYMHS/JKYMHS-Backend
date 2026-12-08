package com.jkymhs.backend.domain.trip.service;

import com.jkymhs.backend.domain.content.entity.BatchJobLog;
import com.jkymhs.backend.domain.content.entity.BatchJobName;
import com.jkymhs.backend.domain.content.entity.BatchJobStatus;
import com.jkymhs.backend.domain.content.service.BatchJobLogService;
import com.jkymhs.backend.domain.trip.entity.Trip;
import com.jkymhs.backend.domain.trip.repository.TripRepository;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.domain.user.service.UserConsentService;
import com.jkymhs.backend.domain.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class VisitCheckMailJob {
    private static final Set<ConsentType> MAIL_CONSENTS =
            EnumSet.of(ConsentType.BEHAVIOR_DATA, ConsentType.EMAIL_NOTIFICATION);

    private final TripRepository tripRepository;
    private final VisitCheckService visitCheckService;
    private final UserConsentService userConsentService;
    private final UserService userService;
    private final VisitCheckMailSender mailSender;
    private final VisitCheckProperties properties;
    private final BatchJobLogService batchJobLogService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Scheduled(cron = "${visit-check.mail-cron:0 0 10 * * *}", zone = "Asia/Seoul")
    public void scheduledRun() {
        run();
    }

    public VisitCheckMailResult run() {
        BatchJobLog jobLog = batchJobLogService.start(BatchJobName.VISIT_CHECK_MAIL);
        int sent = 0;
        int failed = 0;
        try {
            LocalDate today = LocalDate.now(clock);
            List<Trip> trips = visitCheckService.filterEligible(tripRepository.findVisitMailCandidates(today,
                    today.minusDays(properties.mailLookbackDays())), today);
            List<Long> userIds = trips.stream().map(Trip::getUserId).distinct().toList();
            Set<Long> agreed = userConsentService.findUserIdsAgreedToAll(userIds, MAIL_CONSENTS);
            Map<Long, String> emails = userService.getEmails(agreed);
            for (Trip trip : trips) {
                String email = emails.get(trip.getUserId());
                if (email == null) {
                    continue;
                }
                // 다른 실행(다른 인스턴스·겹친 스케줄)이 먼저 선점했으면 건너뛴다
                LocalDateTime claimedAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
                if (!claim(trip.getId(), claimedAt)) {
                    continue;
                }
                try {
                    mailSender.send(email, trip);
                } catch (MailException e) {
                    log.warn("방문 확인 메일 발송 실패 tripId={}: {}", trip.getId(), e.getMessage());
                    release(trip.getId(), claimedAt);
                    failed++;
                    continue;
                } catch (RuntimeException e) {
                    release(trip.getId(), claimedAt);
                    throw e;
                }
                markSent(trip.getId(), claimedAt);
                sent++;
            }
            batchJobLogService.finish(jobLog, failed == 0 ? BatchJobStatus.SUCCESS : BatchJobStatus.PARTIAL,
                    sent, failed, 0, null);
            return new VisitCheckMailResult(sent, failed);
        } catch (RuntimeException e) {
            log.error("방문 확인 메일 배치 실패", e);
            batchJobLogService.finish(jobLog, BatchJobStatus.FAILED, sent, failed, 0, e.getClass().getSimpleName());
            throw e;
        }
    }

    private boolean claim(Long tripId, LocalDateTime claimedAt) {
        LocalDateTime staleBefore = claimedAt.minus(properties.mailClaimTimeout());
        Integer updated = transactionTemplate.execute(
                status -> tripRepository.claimVisitEmail(tripId, claimedAt, staleBefore));
        return updated != null && updated == 1;
    }

    private void markSent(Long tripId, LocalDateTime claimedAt) {
        LocalDateTime sentAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
        Integer updated = transactionTemplate.execute(
                status -> tripRepository.markVisitEmailSent(tripId, claimedAt, sentAt));
        if (updated == null || updated != 1) {
            // 발송이 제한 시간보다 오래 걸려 다른 실행이 선점을 다시 가져간 경우. 메일이 한 번 더 갈 수 있다
            log.warn("방문 확인 메일은 보냈지만 선점이 넘어가 보낸 시각을 남기지 못함 tripId={}", tripId);
        }
    }

    private void release(Long tripId, LocalDateTime claimedAt) {
        transactionTemplate.executeWithoutResult(status -> tripRepository.releaseVisitEmail(tripId, claimedAt));
    }
}
