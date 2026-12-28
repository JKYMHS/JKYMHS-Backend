package com.jkymhs.backend.domain.behavior.service;

import com.jkymhs.backend.global.event.BehaviorSignalEvent;
import com.jkymhs.backend.global.event.ScheduleSaveSignalEvent;
import com.jkymhs.backend.global.event.VisitCheckSignalEvent;
import com.jkymhs.backend.global.event.WishChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class BehaviorSignalListener {

    private final BehaviorRecorder behaviorRecorder;

    @Async(BehaviorConfig.EXECUTOR)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(BehaviorSignalEvent event) {
        behaviorRecorder.record(event);
    }

    @Async(BehaviorConfig.EXECUTOR)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(ScheduleSaveSignalEvent event) {
        behaviorRecorder.recordScheduleSave(event);
    }

    @Async(BehaviorConfig.EXECUTOR)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(VisitCheckSignalEvent event) {
        behaviorRecorder.recordVisitCheck(event);
    }

    @Async(BehaviorConfig.EXECUTOR)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(WishChangedEvent event) {
        behaviorRecorder.syncWish(event);
    }
}
