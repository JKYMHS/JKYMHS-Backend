package com.jkymhs.backend.global.event;

/** 찜을 추가하거나 지웠다는 신호. 받는 쪽은 지금 찜 상태를 다시 읽어 행동 기록을 맞춘다 */
public record WishChangedEvent(Long userId, Long contentId) {
}
