package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.support.IntegrationTestSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 과제 01b: CSV 전체 적재(TourCsvImporter.importFrom)의 최초 적재·재적재를 운영 JDBC URL 그대로 잰다.
 * 소개 정보(content_details.csv) 반영 구간이 대부분을 차지한다.
 *
 * 각 워밍업 1회 + 측정 3회 중앙값. 서버 카운터는 SHOW GLOBAL STATUS 차이 (컨테이너는 이 테스트 JVM만 쓴다).
 * 회차마다 결과 데이터 지문(시각 컬럼을 뺀 contents·content_details 내용 해시, 행 수, DISTINCT 수)을 남겨
 * 전·후와 회차 사이에 같은지 확인한다.
 * 결과: build/bench/01b/results.tsv
 * 실행: ./gradlew bench --no-daemon --tests 'com.jkymhs.backend.bench.IntroBatchBench'
 */
@Tag("bench")
@Import(ProdUrlBatchBench.ProdUrlConfig.class)
class IntroBatchBench extends IntegrationTestSupport {

    private static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "tools/tourapi/data"));
    private static final Path OUT = Path.of("build/bench/01b");
    private static final int WARMUP = 1;
    private static final int RUNS = 3;
    private static final List<String> COUNTERS = List.of("Questions", "Com_select", "Com_insert", "Com_update",
            "Com_commit", "Handler_write", "Handler_update", "Handler_commit");
    // 적재 시각이 들어가 회차마다 달라지는 컬럼은 지문에서 뺀다
    private static final Set<String> TIME_COLUMNS = Set.of("created_at", "updated_at", "intro_fetched_at",
            "fetched_at", "overview_fetched_at");

    @Autowired
    private TourCsvImporter importer;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Connection root;
    private final List<String> results = new ArrayList<>();

    @Test
    void run() throws Exception {
        Files.createDirectories(OUT);
        root = DriverManager.getConnection(ProdUrlBatchBench.prodUrl(), "root", "test");
        try {
            String url = jdbcTemplate.execute((ConnectionCallback<String>) c -> c.getMetaData().getURL());
            assertThat(url).isEqualTo(ProdUrlBatchBench.prodUrl());
            results.add("# env\turl=" + url + ", jvm=" + Runtime.version()
                    + ", cpus=" + Runtime.getRuntime().availableProcessors());
            results.add(String.join("\t", "label", "runs", "median_ms", "min_ms", "max_ms", "all_ms",
                    String.join("\t", COUNTERS), "fingerprint"));
            String[] expected = new String[1];
            bench("import first-load", true, expected);
            bench("import reload", false, expected);
        } finally {
            Files.write(OUT.resolve("results.tsv"), results);
            root.close();
        }
    }

    private void bench(String label, boolean truncateFirst, String[] expected) throws SQLException {
        double[] ms = new double[RUNS];
        Map<String, Long> delta = Map.of();
        String fingerprint = null;
        for (int i = 0; i < WARMUP + RUNS; i++) {
            if (truncateFirst) {
                truncateAll();
            }
            Map<String, Long> before = status();
            long start = System.nanoTime();
            importer.importFrom(CSV_DIR);
            long elapsed = System.nanoTime() - start;
            Map<String, Long> d = diff(before, status());
            fingerprint = fingerprint();
            if (expected[0] == null) {
                expected[0] = fingerprint;
            }
            assertThat(fingerprint).as(label + " run " + i + " fingerprint").isEqualTo(expected[0]);
            if (i >= WARMUP) {
                ms[i - WARMUP] = elapsed / 1_000_000.0;
                delta = d;
            }
            System.out.printf("[bench01b] %s run %d%s: %.0f ms %s %s%n", label, i, i < WARMUP ? " (warmup)" : "",
                    elapsed / 1_000_000.0, d, fingerprint);
        }
        double[] sorted = ms.clone();
        Arrays.sort(sorted);
        List<String> cols = new ArrayList<>(List.of(label, String.valueOf(RUNS), fmt(sorted[RUNS / 2]),
                fmt(sorted[0]), fmt(sorted[RUNS - 1]),
                Arrays.toString(Arrays.stream(ms).mapToObj(IntroBatchBench::fmt).toArray())));
        for (String key : COUNTERS) {
            cols.add(String.valueOf(delta.get(key)));
        }
        cols.add(fingerprint);
        String line = String.join("\t", cols);
        System.out.println("[bench01b-result] " + line);
        results.add(line);
    }

    /** 행 수·DISTINCT 수와, 시각 컬럼을 뺀 전체 내용 해시. 같은 CSV면 회차·전후 모두 같아야 한다. */
    private String fingerprint() {
        Map<String, Object> c = jdbcTemplate.queryForMap("SELECT COUNT(*) AS n, COUNT(DISTINCT id) AS d, "
                + "SUM(intro_fetched_at IS NOT NULL) AS intro FROM contents");
        Map<String, Object> det = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS n, COUNT(DISTINCT content_id) AS d FROM content_details");
        long images = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM content_images", Long.class);
        return "contents=" + c.get("n") + "/distinct=" + c.get("d") + "/intro_fetched=" + c.get("intro")
                + "/hash=" + tableHash("contents")
                + ";details=" + det.get("n") + "/distinct=" + det.get("d")
                + "/hash=" + tableHash("content_details")
                + ";images=" + images;
    }

    private String tableHash(String table) {
        List<String> columns = jdbcTemplate.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position", String.class, table);
        String row = columns.stream().filter(col -> !TIME_COLUMNS.contains(col))
                // NULL은 'N', 값은 'V길이:값'으로 적어 NULL과 문자열, 값 안의 '|'를 서로 구분한다
                .map(col -> {
                    String value = "CAST(`" + col + "` AS CHAR)";
                    return "CASE WHEN `" + col + "` IS NULL THEN 'N' "
                            + "ELSE CONCAT('V', CHAR_LENGTH(" + value + "), ':', " + value + ") END";
                })
                .reduce((a, b) -> a + ", '|', " + b).orElseThrow();
        // 행마다 MD5 앞 15자리(60비트)를 더한다: 순서와 무관하고 행이 하나라도 다르면 바뀐다
        return jdbcTemplate.queryForObject("SELECT CONCAT(COUNT(*), ':', COALESCE(SUM(CAST(CONV(LEFT(MD5(CONCAT("
                + row + ")), 15), 16, 10) AS UNSIGNED)), 0)) FROM " + table, String.class);
    }

    private Map<String, Long> status() throws SQLException {
        Map<String, Long> values = new LinkedHashMap<>();
        try (Statement st = root.createStatement(); ResultSet rs = st.executeQuery("SHOW GLOBAL STATUS")) {
            while (rs.next()) {
                if (COUNTERS.contains(rs.getString(1))) {
                    values.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return values;
    }

    private static Map<String, Long> diff(Map<String, Long> before, Map<String, Long> after) {
        Map<String, Long> delta = new LinkedHashMap<>();
        for (String key : COUNTERS) {
            delta.put(key, after.getOrDefault(key, 0L) - before.getOrDefault(key, 0L));
        }
        return delta;
    }

    private void truncateAll() {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            try (Statement statement = connection.createStatement()) {
                List<String> tables = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery("SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'")) {
                    while (rs.next()) {
                        tables.add(rs.getString(1));
                    }
                }
                statement.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    for (String table : tables) {
                        statement.execute("TRUNCATE TABLE `" + table + "`");
                    }
                } finally {
                    statement.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    private static String fmt(double v) {
        return String.format("%.0f", v);
    }
}
