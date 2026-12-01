package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.entity.Content;
import com.jkymhs.backend.domain.content.repository.ContentRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

/**
 * A2: JPA를 잘 쓴 경우. persist(SELECT 없이 INSERT 예약) + hibernate.jdbc.batch_size=1000.
 * 새 행만 넣을 수 있어서 (중복 id면 예외) 최초 적재만 잰다. 재적재(갱신)는 JPA로는 merge(A1)뿐이다.
 */
@TestPropertySource(properties = {
        "spring.jpa.properties.hibernate.jdbc.batch_size=1000",
        "spring.jpa.properties.hibernate.order_inserts=true"
})
class JpaPersistBatchBench extends LoadBenchSupport {

    @Autowired
    private ContentRepository contentRepository;

    @PersistenceContext
    private EntityManager em;

    String label() {
        return "A2 jpa persist + batch_size=1000";
    }

    @Test
    void run() {
        printEnvironment();
        prepareReferenceDataAndSources();
        List<Content> entities = tx.execute(status -> contentRepository.findAll());
        long rows = entities.size();

        bench(label() + " / first-load", 2, 5, rows, i -> {
            truncateContents();
            return () -> {
                for (List<Content> chunk : chunks(entities)) {
                    tx.executeWithoutResult(status -> {
                        chunk.forEach(em::persist);
                        em.flush();
                        em.clear();
                    });
                }
            };
        });
    }
}
