package com.jkymhs.backend.global.event;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 일정에 장소들을 담았다는 행동 신호 (SCHEDULE_SAVE). 한 번의 저장에서 새로 담은 장소를 묶어서 한 번에 보낸다.
 * 장소마다 {@link BehaviorSignalEvent}를 내면 기록·프로필 재계산이 장소 수만큼 반복되기 때문이다.
 */
public record ScheduleSaveSignalEvent(
        Long userId,
        List<Long> contentIds,
        String companion,
        Long tripId,
        LocalDateTime occurredAt
) {

    public ScheduleSaveSignalEvent {
        contentIds = List.copyOf(contentIds);
    }
}
