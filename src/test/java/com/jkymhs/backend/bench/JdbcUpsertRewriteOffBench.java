package com.jkymhs.backend.bench;

/** B: 지금 운영 설정 (rewriteBatchedStatements 없음). */
class JdbcUpsertRewriteOffBench extends JdbcUpsertBenchBase {

    @Override
    String label() {
        return "B jdbc batch upsert (rewrite off)";
    }
}
