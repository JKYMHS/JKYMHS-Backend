package com.jkymhs.backend.domain.behavior;

import com.jkymhs.backend.domain.behavior.entity.BehaviorEvent;
import com.jkymhs.backend.domain.behavior.repository.BehaviorEventRepository;
import com.jkymhs.backend.domain.behavior.service.BehaviorRecorder;
import com.jkymhs.backend.domain.content.entity.ContentType;
import com.jkymhs.backend.domain.user.entity.User;
import com.jkymhs.backend.domain.wish.BehaviorTestSupport;
import com.jkymhs.backend.global.event.BehaviorSignalEvent;
import com.jkymhs.backend.global.event.BehaviorSignalType;
import com.jkymhs.backend.global.event.ScheduleSaveSignalEvent;
import com.jkymhs.backend.global.event.VisitCheckSignalEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;

import static com.jkymhs.backend.domain.content.ContentFixtures.attraction;
import static com.jkymhs.backend.domain.content.ContentFixtures.content;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 일정 저장 묶음 기록(ScheduleSaveSignalEvent)이 장소마다 SCHEDULE_SAVE를 하나씩 기록하던 방식과 같은 결과를 남기는지 본다.
 * 같은 기존 행동을 가진 회원 둘에게 한쪽은 장소별 기록, 다른 쪽은 묶음 기록을 하고 세 테이블을 회원 id·행 id를 빼고 비교한다.
 * 시계가 고정이라 occurred_at·created_at·updated_at·점수까지 그대로 같아야 한다.
 */
class ScheduleSaveBatchRecordTest extends BehaviorTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 9, 10, 0);
    private static final long TRIP_ID = 77L;
    // 999는 없는 콘텐츠 (분류 없이 기록된다)
    private static final List<Long> PLACES = List.of(1L, 2L, 3L, 4L, 999L, 5L);

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private BehaviorRecorder behaviorRecorder;

    @Autowired
    private BehaviorEventRepository behaviorEventRepository;

    @BeforeEach
    void setUp() {
        saveContents(attraction(1L, "경복궁", "11", "110"),
                content(2L, ContentType.ATTRACTION, "박물관", "11", "140", "VE", "VE07", "VE070100", null, null),
                content(3L, ContentType.ATTRACTION, "창덕궁", "11", "110", "HS", "HS01", "HS010100", null, null),
                content(4L, ContentType.RESTAURANT, "한식당", "11", "110", "FD", "FD01", "FD010100", null, null),
                content(5L, ContentType.ATTRACTION, "전시관", "11", "140", "VE", "VE07", "VE070100", null, null));
    }

    @Test
    @DisplayName("동의한 회원: 저장 로그·행동·공통/동행 프로필이 장소별 기록과 같다")
    void sameAsPerPlaceWithConsent() {
        User perPlace = saveUser(true);
        User batch = saveUser(true);
        seedHistory(perPlace);
        seedHistory(batch);

        for (Long contentId : PLACES) {
            behaviorRecorder.record(new BehaviorSignalEvent(perPlace.getId(), contentId, BehaviorSignalType.SCHEDULE_SAVE,
                    "kids", TRIP_ID, NOW));
        }
        eventPublisher.publishEvent(new ScheduleSaveSignalEvent(batch.getId(), PLACES, "kids", TRIP_ID, NOW));

        // 기존 행동 중 SCHEDULE_SAVE 2건도 저장 로그를 남긴다
        assertThat(saveLogs(batch)).hasSize(PLACES.size() + 2).isEqualTo(saveLogs(perPlace));
        assertThat(behaviorEvents(batch)).hasSize(PLACES.size() + 4).isEqualTo(behaviorEvents(perPlace));
        assertThat(profiles(batch)).isNotEmpty().isEqualTo(profiles(perPlace));
        assertThat(profiles(batch)).anyMatch(row -> row.startsWith("kids\t"));
    }

    @Test
    @DisplayName("동의하지 않은 회원: 저장 로그만 장소 수만큼 남고 행동·프로필은 없다")
    void onlySaveLogsWithoutConsent() {
        User perPlace = saveUser(false);
        User batch = saveUser(false);

        for (Long contentId : PLACES) {
            behaviorRecorder.record(new BehaviorSignalEvent(perPlace.getId(), contentId, BehaviorSignalType.SCHEDULE_SAVE,
                    "kids", TRIP_ID, NOW));
        }
        eventPublisher.publishEvent(new ScheduleSaveSignalEvent(batch.getId(), PLACES, "kids", TRIP_ID, NOW));

        assertThat(saveLogs(batch)).hasSize(PLACES.size()).isEqualTo(saveLogs(perPlace));
        assertThat(behaviorEvents(batch)).isEmpty();
        assertThat(behaviorEvents(perPlace)).isEmpty();
        assertThat(profiles(batch)).isEmpty();
        assertThat(profiles(perPlace)).isEmpty();
    }

    @Test
    @DisplayName("동행이 없으면 공통 프로필만 계산한다")
    void withoutCompanionOnlyCommon() {
        User perPlace = saveUser(true);
        User batch = saveUser(true);

        for (Long contentId : PLACES) {
            behaviorRecorder.record(new BehaviorSignalEvent(perPlace.getId(), contentId, BehaviorSignalType.SCHEDULE_SAVE,
                    null, null, NOW));
        }
        eventPublisher.publishEvent(new ScheduleSaveSignalEvent(batch.getId(), PLACES, null, null, NOW));

        assertThat(behaviorEvents(batch)).isEqualTo(behaviorEvents(perPlace));
        assertThat(profiles(batch)).isEqualTo(profiles(perPlace)).allMatch(row -> row.startsWith("common\t"));
    }

    @Test
    @DisplayName("방문 확인 묶음 기록도 장소마다 만족도별로 기록한 것과 행동·프로필이 같다")
    void visitCheckSameAsPerPlace() {
        User perPlace = saveUser(true);
        User batch = saveUser(true);
        seedHistory(perPlace);
        seedHistory(batch);
        List<VisitCheckSignalEvent.Signal> signals = List.of(
                new VisitCheckSignalEvent.Signal(1L, BehaviorSignalType.VISIT_SATISFIED),
                new VisitCheckSignalEvent.Signal(2L, BehaviorSignalType.VISIT_NEUTRAL),
                new VisitCheckSignalEvent.Signal(4L, BehaviorSignalType.VISIT_UNSATISFIED),
                new VisitCheckSignalEvent.Signal(999L, BehaviorSignalType.VISIT_SATISFIED));

        for (VisitCheckSignalEvent.Signal signal : signals) {
            behaviorRecorder.record(new BehaviorSignalEvent(perPlace.getId(), signal.contentId(), signal.type(),
                    "kids", TRIP_ID, NOW));
        }
        eventPublisher.publishEvent(new VisitCheckSignalEvent(batch.getId(), signals, "kids", TRIP_ID, NOW));

        assertThat(behaviorEvents(batch)).hasSize(signals.size() + 4).isEqualTo(behaviorEvents(perPlace));
        assertThat(profiles(batch)).isNotEmpty().isEqualTo(profiles(perPlace));
        assertThat(saveLogs(batch)).isEqualTo(saveLogs(perPlace));
    }

    @Test
    @DisplayName("JVM 기본 시간대가 KST가 아니어도 묶음 기록과 장소별(JPA) 기록이 같은 시각을 저장·조회한다")
    void sameTimestampWhenDefaultTimeZoneIsNotKst() {
        User perPlace = saveUser(true);
        User batch = saveUser(true);
        TimeZone original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        try {
            for (Long contentId : PLACES) {
                behaviorRecorder.record(new BehaviorSignalEvent(perPlace.getId(), contentId,
                        BehaviorSignalType.SCHEDULE_SAVE, "kids", TRIP_ID, NOW));
            }
            eventPublisher.publishEvent(new ScheduleSaveSignalEvent(batch.getId(), PLACES, "kids", TRIP_ID, NOW));

            assertThat(saveLogs(batch)).hasSize(PLACES.size()).isEqualTo(saveLogs(perPlace));
            assertThat(behaviorEvents(batch)).hasSize(PLACES.size()).isEqualTo(behaviorEvents(perPlace));
            assertThat(behaviorEventRepository.findAllByUserIdAndOccurredAtGreaterThanEqual(batch.getId(), NOW))
                    .hasSize(PLACES.size()).extracting(BehaviorEvent::getOccurredAt).containsOnly(NOW);
            assertThat(profiles(batch)).isNotEmpty().isEqualTo(profiles(perPlace));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    /** 기존 행동: 다른 동행·지난 시각·창 밖(181일 전) 포함 */
    private void seedHistory(User user) {
        publish(user, 1L, BehaviorSignalType.WISH, null, NOW.minusDays(30));
        publish(user, 2L, BehaviorSignalType.VISIT_SATISFIED, "kids", NOW.minusDays(60));
        publish(user, 4L, BehaviorSignalType.SCHEDULE_SAVE, "couple", NOW.minusDays(10));
        publish(user, 3L, BehaviorSignalType.SCHEDULE_SAVE, "kids", NOW.minusDays(181));
    }

    private void publish(User user, long contentId, BehaviorSignalType type, String companion, LocalDateTime at) {
        eventPublisher.publishEvent(new BehaviorSignalEvent(user.getId(), contentId, type, companion, null, at));
    }

    private List<String> saveLogs(User user) {
        return jdbcTemplate.query("SELECT content_id, created_at FROM content_save_logs WHERE user_id = ? "
                + "ORDER BY content_id, created_at", (rs, i) -> rs.getString(1) + "\t" + rs.getString(2), user.getId());
    }

    private List<String> behaviorEvents(User user) {
        return jdbcTemplate.query("""
                SELECT content_id, lcls2, event_type, weight, companion, trip_id, occurred_at FROM behavior_events
                WHERE user_id = ? ORDER BY content_id, event_type, occurred_at""", (rs, i) -> String.join("\t",
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getString(7)), user.getId());
    }

    private List<String> profiles(User user) {
        return jdbcTemplate.query("""
                SELECT profile_key, lcls2, score, signal_count, updated_at FROM preference_profiles
                WHERE user_id = ? ORDER BY profile_key, lcls2""", (rs, i) -> String.join("\t", rs.getString(1),
                rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), user.getId());
    }
}
