package com.jkymhs.backend.bench;

import org.springframework.test.context.TestPropertySource;

/** C: B + rewriteBatchedStatements=true (Hikari가 드라이버 속성으로 넘긴다). */
@TestPropertySource(properties = "spring.datasource.hikari.data-source-properties.rewriteBatchedStatements=true")
class JdbcUpsertRewriteOnBench extends JdbcUpsertBenchBase {

    @Override
    String label() {
        return "C jdbc batch upsert (rewrite on)";
    }
}
