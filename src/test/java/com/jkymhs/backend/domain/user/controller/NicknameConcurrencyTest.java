package com.jkymhs.backend.domain.user.controller;

import com.jkymhs.backend.domain.user.entity.User;
import com.jkymhs.backend.domain.user.service.MemberService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class NicknameConcurrencyTest extends MemberApiTestSupport {

    private static final String NEW_PASSWORD = "newpass123";

    @Autowired
    private MemberService memberService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("비밀번호 변경이 커밋되기 전에 닉네임을 바꿔도 새 비밀번호가 옛것으로 돌아가지 않는다")
    void nicknameChangeKeepsNewPassword() throws Exception {
        Long userId = saveEmailUser().getId();

        CompletableFuture<Void> nickname = transactionTemplate.execute(status -> {
            memberService.changePassword(userId, PASSWORD, NEW_PASSWORD, "test");
            CompletableFuture<Void> running = CompletableFuture.runAsync(
                    () -> memberService.changeNickname(userId, "새이름"));
            awaitRowLockWait();
            return running;
        });
        nickname.get(10, TimeUnit.SECONDS);

        User user = userRepository.findById(userId).orElseThrow();
        assertThat(user.getNickname()).isEqualTo("새이름");
        assertThat(passwordEncoder.matches(NEW_PASSWORD, user.getPasswordHash())).isTrue();
    }

    // 닉네임 변경이 회원 행 잠금을 기다리기 시작할 때까지 기다린다
    private void awaitRowLockWait() {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Integer waits = jdbcTemplate.queryForObject("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_current_waits'",
                    (rs, i) -> rs.getInt(2));
            if (waits != null && waits > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("닉네임 변경이 잠금을 기다리지 않음");
    }
}
