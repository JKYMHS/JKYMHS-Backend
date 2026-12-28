package com.jkymhs.backend.global.event;

import java.time.LocalDateTime;
import java.util.List;

/** 방문 확인 한 번에 새로 답한 장소들의 행동 신호. 장소마다 기록·프로필 재계산이 반복되지 않게 묶어서 보낸다 */
public record VisitCheckSignalEvent(
        Long userId,
        List<Signal> signals,
        String companion,
        Long tripId,
        LocalDateTime occurredAt
) {

    public VisitCheckSignalEvent {
        signals = List.copyOf(signals);
    }

    public record Signal(Long contentId, BehaviorSignalType type) {
    }
}
