package com.jkymhs.backend.domain.behavior.service;

import com.jkymhs.backend.domain.behavior.entity.BehaviorEvent;
import com.jkymhs.backend.domain.behavior.entity.ContentSaveLog;
import com.jkymhs.backend.domain.behavior.repository.BehaviorEventRepository;
import com.jkymhs.backend.domain.behavior.repository.ContentSaveLogRepository;
import com.jkymhs.backend.domain.content.service.ContentService;
import com.jkymhs.backend.domain.content.service.ContentSnapshot;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.domain.user.service.UserConsentService;
import com.jkymhs.backend.domain.wish.service.WishService;
import com.jkymhs.backend.global.event.BehaviorSignalEvent;
import com.jkymhs.backend.global.event.BehaviorSignalType;
import com.jkymhs.backend.global.event.ScheduleSaveSignalEvent;
import com.jkymhs.backend.global.event.VisitCheckSignalEvent;
import com.jkymhs.backend.global.event.WishChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class BehaviorRecorder {

    private final ContentSaveLogRepository contentSaveLogRepository;
    private final BehaviorEventRepository behaviorEventRepository;
    private final PreferenceProfileService preferenceProfileService;
    private final UserConsentService userConsentService;
    private final ContentService contentService;
    private final WishService wishService;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(BehaviorSignalEvent event) {
        LocalDateTime occurredAt = (event.occurredAt() != null ? event.occurredAt() : LocalDateTime.now(clock))
                .truncatedTo(ChronoUnit.MICROS);

        if (event.type() == BehaviorSignalType.SCHEDULE_SAVE) {
            contentSaveLogRepository.save(ContentSaveLog.create(event.userId(), event.contentId(), occurredAt));
        }

        if (!userConsentService.isAgreed(event.userId(), ConsentType.BEHAVIOR_DATA)) {
            return;
        }
        ContentSnapshot content = contentService.findSnapshots(List.of(event.contentId())).get(event.contentId());
        String lcls2 = content == null ? null : content.lcls2();
        behaviorEventRepository.save(BehaviorEvent.create(event.userId(), event.contentId(), lcls2, event.type(),
                event.companion(), event.tripId(), occurredAt));

        preferenceProfileService.recompute(event.userId(), PreferenceProfileService.COMMON);
        if (event.companion() != null) {
            preferenceProfileService.recompute(event.userId(), event.companion());
        }
    }

    /**
     * 한 번의 일정 저장에서 담은 장소들을 한꺼번에 기록한다. 장소마다 {@link #record}를 부른 것과 결과가 같다:
     * 저장 로그는 동의와 상관없이 남기고, 동의했으면 행동을 남긴 뒤 공통·동행 프로필을 다시 계산한다.
     * 다만 저장 로그·행동은 여러 행 INSERT 한 번씩, 동의·콘텐츠 조회와 프로필 재계산은 장소 수와 상관없이 한 번씩 한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordScheduleSave(ScheduleSaveSignalEvent event) {
        List<Long> contentIds = event.contentIds();
        if (contentIds.isEmpty()) {
            return;
        }
        LocalDateTime occurredAt = (event.occurredAt() != null ? event.occurredAt() : LocalDateTime.now(clock))
                .truncatedTo(ChronoUnit.MICROS);
        // LocalDateTime을 그대로 넘기면 드라이버가 시간대 변환 없이 저장한다. JPA(Hibernate)처럼 Timestamp로 넘겨
        // JVM 기본 시간대가 KST가 아니어도 record()로 저장한 행과 같은 값이 되게 한다
        Timestamp occurredAtTs = Timestamp.valueOf(occurredAt);

        List<Object> logArgs = new ArrayList<>();
        for (Long contentId : contentIds) {
            Collections.addAll(logArgs, event.userId(), contentId, occurredAtTs);
        }
        jdbcTemplate.update("INSERT INTO content_save_logs (user_id, content_id, created_at) VALUES "
                + rows("(?, ?, ?)", contentIds.size()), logArgs.toArray());

        recordAll(event.userId(), contentIds.stream()
                .map(id -> new VisitCheckSignalEvent.Signal(id, BehaviorSignalType.SCHEDULE_SAVE)).toList(),
                event.companion(), event.tripId(), occurredAtTs);
    }

    /** 방문 확인 한 번에 답한 장소들을 한꺼번에 기록한다. 장소마다 {@link #record}를 부른 것과 결과가 같다 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordVisitCheck(VisitCheckSignalEvent event) {
        if (event.signals().isEmpty()) {
            return;
        }
        LocalDateTime occurredAt = (event.occurredAt() != null ? event.occurredAt() : LocalDateTime.now(clock))
                .truncatedTo(ChronoUnit.MICROS);
        recordAll(event.userId(), event.signals(), event.companion(), event.tripId(), Timestamp.valueOf(occurredAt));
    }

    private void recordAll(Long userId, List<VisitCheckSignalEvent.Signal> signals, String companion, Long tripId,
                           Timestamp occurredAt) {
        if (!userConsentService.isAgreed(userId, ConsentType.BEHAVIOR_DATA)) {
            return;
        }
        Map<Long, ContentSnapshot> contents = contentService.findSnapshots(
                signals.stream().map(VisitCheckSignalEvent.Signal::contentId).distinct().toList());
        List<Object> eventArgs = new ArrayList<>();
        for (VisitCheckSignalEvent.Signal signal : signals) {
            ContentSnapshot content = contents.get(signal.contentId());
            Collections.addAll(eventArgs, userId, signal.contentId(), content == null ? null : content.lcls2(),
                    signal.type().name(), signal.type().getWeight(), companion, tripId, occurredAt);
        }
        jdbcTemplate.update("INSERT INTO behavior_events (user_id, content_id, lcls2, event_type, weight, companion, "
                + "trip_id, occurred_at) VALUES " + rows("(?, ?, ?, ?, ?, ?, ?, ?)", signals.size()),
                eventArgs.toArray());

        preferenceProfileService.recompute(userId, PreferenceProfileService.COMMON);
        if (companion != null) {
            preferenceProfileService.recompute(userId, companion);
        }
    }

    /**
     * 찜 행동을 지금 찜 상태에 맞춘다: 찜했으면 WISH 하나, 풀었으면 없음. 찜을 되풀이해도 점수가 쌓이지 않는다.
     * 같은 회원의 추가·해제 이벤트가 동시에 처리돼도 마지막 상태가 남도록 회원 행을 먼저 잠그고 찜을 읽는다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void syncWish(WishChangedEvent event) {
        Long userId = event.userId();
        Long contentId = event.contentId();
        if (jdbcTemplate.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId).isEmpty()
                || !userConsentService.isAgreed(userId, ConsentType.BEHAVIOR_DATA)) {
            return;
        }
        behaviorEventRepository.deleteAllByUserIdAndContentIdAndEventType(userId, contentId, BehaviorSignalType.WISH);
        wishService.findWishedAt(userId, contentId).ifPresent(wishedAt -> {
            ContentSnapshot content = contentService.findSnapshots(List.of(contentId)).get(contentId);
            behaviorEventRepository.save(BehaviorEvent.create(userId, contentId, content == null ? null : content.lcls2(),
                    BehaviorSignalType.WISH, null, null, wishedAt));
        });
        preferenceProfileService.recompute(userId, PreferenceProfileService.COMMON);
    }

    private static String rows(String row, int count) {
        return String.join(", ", Collections.nCopies(count, row));
    }
}
