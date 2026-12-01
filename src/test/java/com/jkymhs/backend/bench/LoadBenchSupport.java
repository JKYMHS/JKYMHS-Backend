package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.domain.content.service.ContentService;
import com.jkymhs.backend.domain.content.service.ContentSource;
import com.jkymhs.backend.support.IntegrationTestSupport;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 포트폴리오용 적재 측정 (bench/portfolio 전용, develop에 합치지 않는다).
 *
 * 실데이터 CSV(tools/tourapi/data)를 한 번 적재해 지역·분류·카테고리를 채운 뒤, 같은 콘텐츠 데이터를 방식별로 다시 넣으며 잰다.
 * 시간은 DB에 쓰는 구간만 잰다 (CSV 파싱·엔티티 준비·TRUNCATE는 밖에서 한다).
 * 문장 수는 SHOW GLOBAL STATUS 차이로 센다 (측정 중에는 이 테스트만 DB를 쓴다).
 */
@Tag("bench")
abstract class LoadBenchSupport extends IntegrationTestSupport {

    static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "/work/code/project/JKYMHS-Backend/tools/tourapi/data"));
    static final Path RESULT_FILE = Path.of("build/bench/load-results.tsv");
    static final int CHUNK = 1000;
    private static final List<String> COUNTERS = List.of("Questions", "Com_insert", "Com_select", "Com_update");

    @Autowired
    protected TourCsvImporter importer;

    @Autowired
    protected ContentService contentService;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected TransactionTemplate tx;

    /** 지역·분류·카테고리·콘텐츠를 실데이터로 채우고, 적재 대상 콘텐츠(skipReason 없음) 목록을 돌려준다. */
    protected List<ContentSource> prepareReferenceDataAndSources() {
        importer.importFrom(CSV_DIR);
        Object parsed = ReflectionTestUtils.invokeMethod(importer, "readContents", CSV_DIR.resolve("contents.csv"));
        List<ContentSource> all = ReflectionTestUtils.invokeMethod(parsed, "sources");
        return all.stream().filter(s -> s.skipReason() == null).toList();
    }

    protected void truncateContents() {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    statement.execute("TRUNCATE TABLE contents");
                } finally {
                    statement.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    protected long contentCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM contents", Long.class);
    }

    protected static <T> List<List<T>> chunks(List<T> list) {
        List<List<T>> chunks = new ArrayList<>();
        for (int i = 0; i < list.size(); i += CHUNK) {
            chunks.add(list.subList(i, Math.min(i + CHUNK, list.size())));
        }
        return chunks;
    }

    /**
     * prepare(i)는 시간 밖에서 준비하고, 돌려준 Runnable만 잰다. i는 0부터 (워밍업 포함) 회차 번호.
     * 마지막 측정 회차의 상태값 차이를 같이 남긴다 (문장 수는 회차마다 같아야 한다).
     */
    protected void bench(String label, int warmup, int runs, long expectedRows, IntFunction<Runnable> prepare) {
        double[] millis = new double[runs];
        Map<String, Long> delta = Map.of();
        for (int i = 0; i < warmup + runs; i++) {
            Runnable body = prepare.apply(i);
            Map<String, Long> before = status();
            long start = System.nanoTime();
            body.run();
            long elapsed = System.nanoTime() - start;
            Map<String, Long> after = status();
            assertThat(contentCount()).as(label + " row count").isEqualTo(expectedRows);
            if (i >= warmup) {
                millis[i - warmup] = elapsed / 1_000_000.0;
                delta = diff(before, after);
            }
            System.out.printf("[bench] %s run %d%s: %.0f ms %s%n", label, i, i < warmup ? " (warmup)" : "",
                    elapsed / 1_000_000.0, diff(before, after));
        }
        double[] sorted = millis.clone();
        Arrays.sort(sorted);
        double median = sorted[runs / 2];
        String line = String.join("\t", label, String.valueOf(expectedRows), String.valueOf(runs),
                String.format("%.0f", median), String.format("%.0f", sorted[0]), String.format("%.0f", sorted[runs - 1]),
                delta.toString());
        System.out.println("[bench-result] " + line);
        append(line);
    }

    protected void printEnvironment() {
        List<String> lines = new ArrayList<>();
        lines.add("version=" + jdbc.queryForObject("SELECT VERSION()", String.class));
        jdbc.query("SHOW GLOBAL VARIABLES WHERE Variable_name IN ('innodb_buffer_pool_size',"
                        + "'innodb_flush_log_at_trx_commit','sync_binlog','log_bin','max_allowed_packet')",
                rs -> {
                    lines.add(rs.getString(1) + "=" + rs.getString(2));
                });
        String driver = jdbc.execute((ConnectionCallback<String>) c ->
                c.getMetaData().getDriverName() + " " + c.getMetaData().getDriverVersion());
        lines.add("driver=" + driver);
        String env = "# env\t" + String.join(", ", lines);
        System.out.println("[bench-env] " + env);
        append(env);
    }

    private Map<String, Long> status() {
        Map<String, Long> values = new LinkedHashMap<>();
        jdbc.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Com_insert','Com_select','Com_update')",
                rs -> {
                    values.put(rs.getString(1), rs.getLong(2));
                });
        return values;
    }

    private static Map<String, Long> diff(Map<String, Long> before, Map<String, Long> after) {
        Map<String, Long> delta = new LinkedHashMap<>();
        for (String key : COUNTERS) {
            delta.put(key, after.getOrDefault(key, 0L) - before.getOrDefault(key, 0L));
        }
        return delta;
    }

    private static void append(String line) {
        try {
            Files.createDirectories(RESULT_FILE.getParent());
            Files.writeString(RESULT_FILE, line + System.lineSeparator(), StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
