package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.entity.Content;
import com.jkymhs.backend.domain.content.repository.ContentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

/**
 * A1: 순진한 JPA. Content는 id를 직접 넣는 엔티티라 saveAll이 merge로 가고, 건마다 SELECT 후 INSERT/UPDATE가 나간다.
 * 배치 설정 없음 (지금 application.yml 그대로). 1000건씩 saveAll (트랜잭션 하나씩).
 *
 * 같은 데이터를 쓰려고 B 경로로 한 번 적재한 행을 엔티티로 읽어서(준영속) 그대로 다시 넣는다.
 * 의미 차이: merge는 행 전체를 덮어쓰고, upsert는 인기 점수·운영 정보 등을 보존한다. 여기서는 값이 같아서 결과 행은 같다.
 */
class JpaMergeBench extends LoadBenchSupport {

    @Autowired
    private ContentRepository contentRepository;

    @Test
    void run() {
        printEnvironment();
        prepareReferenceDataAndSources();
        List<Content> entities = tx.execute(status -> contentRepository.findAll());
        long rows = entities.size();

        bench("A1 jpa saveAll/merge / first-load", 1, 3, rows, i -> {
            truncateContents();
            return () -> saveAll(entities);
        });

        bench("A1 jpa saveAll/merge / reload", 1, 3, rows, i -> {
            for (Content content : entities) {
                LocalDateTime base = (LocalDateTime) ReflectionTestUtils.getField(content, "tourModifiedAt");
                ReflectionTestUtils.setField(content, "tourModifiedAt",
                        base == null ? LocalDateTime.of(2026, 1, 1, 0, 0) : base.plusDays(1));
            }
            return () -> saveAll(entities);
        });
    }

    private void saveAll(List<Content> entities) {
        for (List<Content> chunk : chunks(entities)) {
            contentRepository.saveAll(chunk);
        }
    }
}
