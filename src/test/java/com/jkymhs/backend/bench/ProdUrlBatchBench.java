package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.domain.content.service.ContentLoadContext;
import com.jkymhs.backend.domain.content.service.ContentSource;
import com.jkymhs.backend.domain.popularity.service.PopularityJob;
import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.support.TestContainers;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.mysql.MySQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 과제 01: 운영 JDBC URL 그대로(application.yml의 spring.datasource.url)에서 batch 작업을 잰다.
 *
 * 테스트 지원 클래스는 URL을 Testcontainers 주소로 바꾸므로, 여기서는 application.yml의 URL 문자열을 그대로 읽어
 * DB_HOST·DB_PORT·DB_NAME 자리에만 컨테이너 값을 넣은 URL로 커넥션 풀을 띄운다. 옵션은 덧붙이지 않는다.
 * 그래서 application.yml만 바꾸면 같은 bench로 before/after를 잰다.
 *
 * 1) CSV 전체 적재 (TourCsvImporter.importFrom, 운영 적재 경로) 최초 적재·재적재
 * 2) 그 안의 콘텐츠 batch upsert 구간만 (ContentService.upsert 1000건씩) 최초 적재·재적재
 * 3) 인기 점수 배치 (PopularityJob.run) 1회
 * 각 워밍업 2회 + 측정 5회 중앙값. 서버 카운터는 SHOW GLOBAL STATUS 차이 (컨테이너는 이 테스트만 쓴다).
 * 실행: ./gradlew --no-daemon bench --tests 'com.jkymhs.backend.bench.ProdUrlBatchBench'
 */
@Tag("bench")
class ProdUrlBatchBench extends TripApiTestSupport {

    private static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "/work/code/project/JKYMHS-Backend/tools/tourapi/data"));
    private static final Path OUT = Path.of("build/bench/prod-url");
    private static final int WARMUP = 2;
    private static final int RUNS = 5;
    private static final int CHUNK = 1000;
    private static final List<String> COUNTERS = List.of("Questions", "Com_insert", "Com_update", "Com_select",
            "Com_delete", "Handler_write", "Handler_update");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_]+)(?::([^}]*))?}");

    @TestConfiguration
    static class ProdUrlConfig {

        /** 풀이 처음 연결을 맺기 전에 JDBC URL을 application.yml의 운영 URL로 바꾼다. */
        @Bean
        static BeanPostProcessor prodJdbcUrl() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof HikariDataSource dataSource) {
                        dataSource.setJdbcUrl(prodUrl());
                    }
                    return bean;
                }
            };
        }
    }

    /** application.yml의 spring.datasource.url 원문에서 DB_HOST·DB_PORT·DB_NAME만 컨테이너 값으로 채운다. */
    static String prodUrl() {
        String raw;
        try {
            List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                    .load("application.yml", new ClassPathResource("application.yml"));
            raw = String.valueOf(sources.getFirst().getProperty("spring.datasource.url"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        MySQLContainer mysql = (MySQLContainer) ReflectionTestUtils.getField(TestContainers.class, "MYSQL");
        Map<String, String> values = Map.of("DB_HOST", mysql.getHost(),
                "DB_PORT", String.valueOf(mysql.getMappedPort(3306)), "DB_NAME", mysql.getDatabaseName());
        Matcher m = PLACEHOLDER.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = values.getOrDefault(m.group(1), m.group(2));
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    @Autowired
    private TourCsvImporter importer;

    @Autowired
    private PopularityJob popularityJob;

    private Connection root;
    private final List<String> results = new ArrayList<>();

    @Test
    void run() throws Exception {
        Files.createDirectories(OUT);
        root = DriverManager.getConnection(prodUrl(), "root", "test");
        try {
            exec("SET GLOBAL log_output = 'TABLE'");
            env();
            importBench();
            upsertOnlyBench();
            popularityBench();
        } finally {
            write("results.tsv", results);
            exec("SET GLOBAL general_log = 'OFF'");
            root.close();
        }
    }

    // ---------- 1) CSV 전체 적재 ----------

    private void importBench() throws Exception {
        long[] expected = new long[2];
        bench("import first-load", () -> {
            truncateAll();
            return () -> importer.importFrom(CSV_DIR);
        }, expected);
        // 재적재: 최초 적재 마지막 회차 뒤에 그대로 7회 (워밍업 2 + 측정 5). 행 수가 그대로여야 한다 (중복 0)
        bench("import reload", () -> () -> importer.importFrom(CSV_DIR), expected);
        rowCheck("after import reload x" + (WARMUP + RUNS), expected);
    }

    // ---------- 2) 콘텐츠 batch upsert 구간만 ----------

    private void upsertOnlyBench() throws Exception {
        Object parsed = ReflectionTestUtils.invokeMethod(importer, "readContents", CSV_DIR.resolve("contents.csv"));
        List<ContentSource> all = ReflectionTestUtils.invokeMethod(parsed, "sources");
        List<ContentSource> sources = all.stream().filter(s -> s.skipReason() == null).toList();
        ContentLoadContext context = contentService.loadContext();
        long[] expected = new long[2];
        bench("contents upsert first-load", () -> {
            truncate("contents");
            return () -> upsertAll(sources, context);
        }, expected);
        bench("contents upsert reload", () -> () -> upsertAll(sources, context), expected);
        rowCheck("after contents upsert reload x" + (WARMUP + RUNS), expected);

        List<String> sqls = capture(() -> upsertAll(sources, context));
        long inserts = sqls.stream().filter(s -> s.startsWith("INSERT INTO contents")).count();
        String line = "SQL\tcontents upsert reload (general_log 1회)\tentries=" + sqls.size()
                + "\tinsert_entries=" + inserts;
        log(line);
        write("upsert-reload-general-log.txt", sqls.stream().map(ProdUrlBatchBench::abbreviate).toList());
    }

    private void upsertAll(List<ContentSource> sources, ContentLoadContext context) {
        for (int i = 0; i < sources.size(); i += CHUNK) {
            contentService.upsert(sources.subList(i, Math.min(i + CHUNK, sources.size())), context);
        }
    }

    // ---------- 3) 인기 점수 배치 ----------

    private void popularityBench() throws Exception {
        List<Long> contentIds = jdbcTemplate.queryForList(
                "SELECT id FROM contents WHERE is_deleted = 0 ORDER BY id LIMIT 5000", Long.class);
        List<Object[]> rows = new ArrayList<>();
        for (int u = 0; u < 50; u++) {
            long userId = saveUser("viewer" + u + "@example.com").getId();
            for (int v = 0; v < 400; v++) {
                long contentId = contentIds.get((u * 97 + v * 13) % contentIds.size());
                LocalDate day = TODAY.minusDays(v % 28);
                rows.add(new Object[]{userId, contentId, day, LocalDateTime.of(day, LocalTime.NOON)});
            }
        }
        jdbcTemplate.batchUpdate("INSERT IGNORE INTO content_views (user_id, content_id, view_date, created_at) "
                + "VALUES (?, ?, ?, ?)", rows);
        long views = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM content_views", Long.class);

        int[] scored = new int[1];
        double[] ms = new double[RUNS];
        Map<String, Long> delta = Map.of();
        for (int i = 0; i < WARMUP + RUNS; i++) {
            Map<String, Long> before = status();
            long start = System.nanoTime();
            scored[0] = popularityJob.run();
            long elapsed = System.nanoTime() - start;
            Map<String, Long> d = diff(before, status());
            if (i >= WARMUP) {
                ms[i - WARMUP] = elapsed / 1_000_000.0;
                delta = d;
            }
            System.out.printf("[bench01] popularity run %d%s: %.0f ms %s%n", i, i < WARMUP ? " (warmup)" : "",
                    elapsed / 1_000_000.0, d);
        }
        assertThat(scored[0]).isPositive();
        double[] sorted = ms.clone();
        Arrays.sort(sorted);
        log(String.join("\t", "popularity (views=" + views + ", scored=" + scored[0] + ")", "rows=-", "runs=" + RUNS,
                "median_ms=" + fmt(sorted[RUNS / 2]), "min_ms=" + fmt(sorted[0]), "max_ms=" + fmt(sorted[RUNS - 1]),
                "all_ms=" + Arrays.toString(Arrays.stream(ms).mapToObj(ProdUrlBatchBench::fmt).toArray()),
                delta.toString()));

        List<String> sqls = capture(() -> popularityJob.run());
        long updateEntries = sqls.stream().filter(s -> s.startsWith("UPDATE contents SET popularity_score = ")
                && !s.contains("= 0 WHERE popularity_score")).count();
        long updateStatements = sqls.stream().filter(s -> s.startsWith("UPDATE contents SET popularity_score = ")
                && !s.contains("= 0 WHERE popularity_score")).mapToLong(ProdUrlBatchBench::statementCount).sum();
        log("SQL\tpopularity (general_log 1회)\tentries=" + sqls.size() + "\tscore_update_entries=" + updateEntries
                + "\tscore_update_statements_in_entries=" + updateStatements);
        write("popularity-general-log.txt", sqls.stream().map(ProdUrlBatchBench::abbreviate).toList());
    }

    // ---------- 측정 도우미 ----------

    @FunctionalInterface
    interface Prepare {
        Runnable apply() throws Exception;
    }

    @FunctionalInterface
    interface Call {
        void run() throws Exception;
    }

    private void bench(String label, Prepare prepare, long[] expected) throws Exception {
        double[] ms = new double[RUNS];
        Map<String, Long> delta = Map.of();
        for (int i = 0; i < WARMUP + RUNS; i++) {
            Runnable body = prepare.apply();
            Map<String, Long> before = status();
            long start = System.nanoTime();
            body.run();
            long elapsed = System.nanoTime() - start;
            Map<String, Long> d = diff(before, status());
            long[] counts = counts();
            if (expected[0] == 0) {
                expected[0] = counts[0];
                expected[1] = counts[1];
            }
            assertThat(counts).as(label + " row counts").containsExactly(expected);
            if (i >= WARMUP) {
                ms[i - WARMUP] = elapsed / 1_000_000.0;
                delta = d;
            }
            System.out.printf("[bench01] %s run %d%s: %.0f ms rows=%s %s%n", label, i, i < WARMUP ? " (warmup)" : "",
                    elapsed / 1_000_000.0, Arrays.toString(counts), d);
        }
        double[] sorted = ms.clone();
        Arrays.sort(sorted);
        log(String.join("\t", label, "rows=" + expected[0] + "/" + expected[1], "runs=" + RUNS,
                "median_ms=" + fmt(sorted[RUNS / 2]), "min_ms=" + fmt(sorted[0]), "max_ms=" + fmt(sorted[RUNS - 1]),
                "all_ms=" + Arrays.toString(Arrays.stream(ms).mapToObj(ProdUrlBatchBench::fmt).toArray()),
                delta.toString()));
    }

    /** {contents 행 수, content_images 행 수} */
    private long[] counts() {
        return new long[]{jdbcTemplate.queryForObject("SELECT COUNT(*) FROM contents", Long.class),
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM content_images", Long.class)};
    }

    private void rowCheck(String label, long[] expected) {
        Map<String, Object> r = jdbcTemplate.queryForMap("SELECT COUNT(*) AS total, COUNT(DISTINCT id) AS ids, "
                + "(SELECT COUNT(*) FROM (SELECT content_id, image_url FROM content_images "
                + "GROUP BY content_id, image_url HAVING COUNT(*) > 1) d) AS dup_images FROM contents");
        log("ROWS\t" + label + "\tcontents=" + r.get("total") + "\tdistinct_ids=" + r.get("ids")
                + "\tcontent_images=" + expected[1] + "\tduplicate_image_pairs=" + r.get("dup_images"));
        assertThat(((Number) r.get("total")).longValue()).isEqualTo(expected[0]);
        assertThat(((Number) r.get("ids")).longValue()).isEqualTo(expected[0]);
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

    /** 한 번 실행하는 동안 서버가 받은 문장 (general_log, command_type=Query). 루트 연결 자신의 문장은 뺀다. */
    private List<String> capture(Call call) throws Exception {
        exec("SET GLOBAL general_log = 'OFF'");
        exec("TRUNCATE TABLE mysql.general_log");
        exec("SET GLOBAL general_log = 'ON'");
        call.run();
        exec("SET GLOBAL general_log = 'OFF'");
        List<String> sqls = new ArrayList<>();
        try (Statement st = root.createStatement();
             ResultSet rs = st.executeQuery("SELECT CONVERT(argument USING utf8mb4) FROM mysql.general_log "
                     + "WHERE command_type = 'Query' AND thread_id <> CONNECTION_ID() ORDER BY event_time")) {
            while (rs.next()) {
                sqls.add(rs.getString(1).replaceAll("\\s+", " ").trim());
            }
        }
        return sqls;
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

    private void truncate(String table) {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    statement.execute("TRUNCATE TABLE `" + table + "`");
                } finally {
                    statement.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    private void env() throws SQLException {
        String info = jdbcTemplate.execute((ConnectionCallback<String>) c -> {
            return "url=" + c.getMetaData().getURL()
                    + ", driver=" + c.getMetaData().getDriverName() + " " + c.getMetaData().getDriverVersion()
                    + ", rewriteBatchedStatements=" + driverProperty(c, "rewriteBatchedStatements")
                    + ", allowMultiQueries=" + driverProperty(c, "allowMultiQueries")
                    + ", useServerPrepStmts=" + driverProperty(c, "useServerPrepStmts");
        });
        assertThat(info).contains("url=" + prodUrl());
        List<String> vars = new ArrayList<>();
        try (Statement st = root.createStatement(); ResultSet rs = st.executeQuery("SHOW GLOBAL VARIABLES WHERE "
                + "Variable_name IN ('version','innodb_buffer_pool_size','innodb_flush_log_at_trx_commit',"
                + "'sync_binlog','log_bin','max_allowed_packet')")) {
            while (rs.next()) {
                vars.add(rs.getString(1) + "=" + rs.getString(2));
            }
        }
        log("# env\t" + info + ", " + String.join(", ", vars) + ", jvm=" + Runtime.version()
                + ", cpus=" + Runtime.getRuntime().availableProcessors() + ", today(clock)=" + TODAY);
    }

    /** 드라이버가 실제로 쓰는 연결 속성 값 (드라이버는 runtimeOnly라 리플렉션으로 읽는다) */
    private static Object driverProperty(Connection c, String name) {
        try {
            Object mysql = c.unwrap(Class.forName("com.mysql.cj.jdbc.JdbcConnection"));
            Object propertySet = ReflectionTestUtils.invokeMethod(mysql, "getPropertySet");
            Object property = ReflectionTestUtils.invokeMethod(propertySet, "getBooleanProperty", name);
            return ReflectionTestUtils.invokeMethod(property, "getValue");
        } catch (ReflectiveOperationException | SQLException e) {
            return "?(" + e.getMessage() + ")";
        }
    }

    private void exec(String sql) throws SQLException {
        try (Statement st = root.createStatement()) {
            st.execute(sql);
        }
    }

    /** 한 general_log 항목에 들어 있는 UPDATE 문장 수 (multi-statement이면 ';'로 이어 붙어 온다) */
    private static long statementCount(String sql) {
        return Arrays.stream(sql.split(";")).filter(s -> s.trim().startsWith("UPDATE")).count();
    }

    private static String abbreviate(String sql) {
        return sql.length() <= 400 ? sql : sql.substring(0, 300) + " ...(" + sql.length() + " chars, "
                + statementCount(sql) + " UPDATE stmts)... " + sql.substring(sql.length() - 80);
    }

    private void log(String line) {
        System.out.println("[bench01-result] " + line);
        results.add(line);
    }

    private static String fmt(double v) {
        return String.format("%.0f", v);
    }

    private static void write(String file, List<String> lines) {
        try {
            Files.write(OUT.resolve(file), lines, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
