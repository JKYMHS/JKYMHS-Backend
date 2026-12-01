package com.jkymhs.backend.bench;

import org.springframework.test.context.TestPropertySource;

/** A2 + rewriteBatchedStatements=true: JPA batch도 드라이버가 여러 행 INSERT로 다시 쓰는지 본다. */
@TestPropertySource(properties = "spring.datasource.hikari.data-source-properties.rewriteBatchedStatements=true")
class JpaPersistBatchRewriteBench extends JpaPersistBatchBench {

    @Override
    String label() {
        return "A2+ jpa persist + batch_size=1000 + rewrite on";
    }
}
