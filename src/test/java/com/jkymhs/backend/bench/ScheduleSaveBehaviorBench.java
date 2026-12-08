package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.behavior.service.BehaviorConfig;
import com.jkymhs.backend.domain.behavior.service.PreferenceProfileService;
import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.domain.user.entity.User;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadPoolExecutor;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 과제 04: 일정안 저장(장소 30곳) 한 번에 행동 기록 비동기 처리까지 나가는 SQL·읽은 행·시간 (bench/portfolio 전용).
 *
 * 실데이터(contents 32,547건)를 넣고, 행동 데이터에 동의한 회원이 이미 behavior_events 0 / 500 / 2,000건을 가진 세 경우에서
 * 동행(friends) 여행의 일정안에 장소 30곳을 PUT /api/trips/{t}/plans/{p}로 저장한다.
 * 비동기 실행기를 실제 스레드 풀로 켜고(async.enabled=true), behavior 실행기가 빌 때까지(큐 0·실행 중 0·받은 작업 = 끝난 작업) 기다린 뒤 잰다.
 *
 * - SQL 수: general_log (제어문 포함 / 제외, SELECT·INSERT·UPDATE·DELETE)
 * - 읽은 행: performance_schema.table_io_waits_summary_by_table의 COUNT_FETCH (테이블별), 전역 Handler_read% 차이
 * - 시간(잠정): 저장 요청 시작부터 비동기 완료까지. 워밍업 2회 + 5회 중앙값. 회차마다 새 회원·같은 시드 데이터
 * - 최종 preference_profiles·behavior_events·content_save_logs 스냅샷 (before/after 정합성 비교용)
 *
 * 다시 실행: ./gradlew --no-daemon bench --tests 'com.jkymhs.backend.bench.ScheduleSaveBehaviorBench'
 */
@Tag("bench")
@TestPropertySource(properties = "async.enabled=true")
class ScheduleSaveBehaviorBench extends TripApiTestSupport {

    private static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "/work/code/project/JKYMHS-Backend/tools/tourapi/data"));
    private static final Path OUT = Path.of("build/bench/behavior");
    private static final int[] EXISTING = {0, 500, 2000};
    private static final int PLACES = 30;
    private static final int WARMUP = 2;
    private static final int RUNS = 5;
    private static final List<String> BEHAVIOR_TABLES = List.of("content_save_logs", "behavior_events",
            "preference_profiles");
    private static final LocalDateTime NOW = LocalDateTime.of(TODAY, java.time.LocalTime.of(10, 0));

    @Autowired
    private TourCsvImporter importer;

    @Autowired
    private PreferenceProfileService preferenceProfileService;

    @Autowired
    @Qualifier(BehaviorConfig.EXECUTOR)
    private TaskExecutor behaviorExecutor;

    @Autowired
    private DataSource dataSource;

    private Connection root;
    private List<long[]> contentPool;      // [id, index into lcls2Pool]
    private List<String> lcls2Pool;
    private List<Long> planPlaces;
    private int userSeq;

    @FunctionalInterface
    interface Call {
        void run() throws Exception;
    }

    @Test
    void run() throws Exception {
        Files.createDirectories(OUT);
        importer.importFrom(CSV_DIR);
        root = rootConnection();
        List<String> lines = new ArrayList<>();
        lines.add(String.join("\t", "existing_events", "sql_all", "sql_data", "select", "insert", "update", "delete",
                "behavior_tables_fetch", "content_save_logs_fetch", "behavior_events_fetch", "preference_profiles_fetch",
                "handler_read_global", "ms_median(잠정)", "ms_min", "ms_max", "profile_rows", "profile_matches_recompute"));
        try {
            exec("SET GLOBAL log_output = 'TABLE'");
            prepareData();
            for (int existing : EXISTING) {
                lines.add(scenario(existing));
            }
        } finally {
            Files.write(OUT.resolve("results.tsv"), lines);
            exec("SET GLOBAL general_log = 'OFF'");
            root.close();
        }
    }

    private void prepareData() throws SQLException, IOException {
        contentPool = new ArrayList<>();
        lcls2Pool = new ArrayList<>();
        Map<String, Integer> lcls2Index = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT id, lcls2 FROM contents WHERE is_deleted = 0 ORDER BY id", rs -> {
            String lcls2 = rs.getString(2);
            int index = lcls2 == null ? -1 : lcls2Index.computeIfAbsent(lcls2, key -> {
                lcls2Pool.add(key);
                return lcls2Pool.size() - 1;
            });
            contentPool.add(new long[]{rs.getLong(1), index});
        });
        List<Long> seoul = jdbcTemplate.queryForList("""
                SELECT id FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0
                  AND sido_region_id = ? ORDER BY id""", Long.class, seoulId);
        Random random = new Random(4);
        List<Long> shuffled = new ArrayList<>(seoul);
        java.util.Collections.shuffle(shuffled, random);
        planPlaces = shuffled.subList(0, PLACES);
        List<String> env = new ArrayList<>();
        try (Statement st = root.createStatement(); ResultSet rs = st.executeQuery("SELECT VERSION()")) {
            rs.next();
            env.add("mysql=" + rs.getString(1));
        }
        ThreadPoolExecutor pool = pool();
        env.add("contents(active)=" + contentPool.size() + " lcls2 kinds=" + lcls2Pool.size()
                + " seoul attractions=" + seoul.size() + " today=" + TODAY);
        env.add("behavior executor core=" + pool.getCorePoolSize() + " max=" + pool.getMaximumPoolSize()
                + " queue=" + (pool.getQueue().remainingCapacity() + pool.getQueue().size()));
        env.add("plan places=" + planPlaces);
        System.out.println("[bench-env] " + env);
        Files.write(OUT.resolve("env.txt"), env);
    }

    private String scenario(int existing) throws Exception {
        // 워밍업 + 시간
        double[] ms = new double[RUNS];
        for (int i = 0; i < WARMUP + RUNS; i++) {
            Prepared p = prepare(existing);
            long start = System.nanoTime();
            saveAndWait(p);
            double elapsed = (System.nanoTime() - start) / 1_000_000.0;
            if (i >= WARMUP) {
                ms[i - WARMUP] = elapsed;
            }
            System.out.printf("[bench] existing=%d run %d%s: %.1f ms%n", existing, i, i < WARMUP ? " (warmup)" : "",
                    elapsed);
        }
        Arrays.sort(ms);

        // SQL·읽은 행 (general_log 켠 회차, 시간은 쓰지 않는다)
        Prepared p = prepare(existing);
        exec("TRUNCATE TABLE performance_schema.table_io_waits_summary_by_table");
        long handlerBefore = globalHandlerReads();
        List<String> sqls = capture(() -> saveAndWait(p));
        long handlerReads = globalHandlerReads() - handlerBefore;
        Map<String, long[]> io = tableIo();

        Files.write(OUT.resolve("sql-" + existing + ".sql"), sqls);
        List<String> ioLines = new ArrayList<>();
        io.forEach((table, v) -> ioLines.add(table + "\tfetch=" + v[0] + "\tinsert=" + v[1] + "\tupdate=" + v[2]
                + "\tdelete=" + v[3]));
        Files.write(OUT.resolve("table-io-" + existing + ".txt"), ioLines);

        List<String> data = sqls.stream().filter(ScheduleSaveBehaviorBench::isData).toList();
        long selects = data.stream().filter(s -> starts(s, "select")).count();
        long inserts = data.stream().filter(s -> starts(s, "insert")).count();
        long updates = data.stream().filter(s -> starts(s, "update")).count();
        long deletes = data.stream().filter(s -> starts(s, "delete")).count();
        long[] fetch = BEHAVIOR_TABLES.stream().mapToLong(t -> io.getOrDefault(t, new long[4])[0]).toArray();

        // 최종 상태 스냅샷 + 같은 이벤트로 다시 계산한 프로필과 같은지 (동시 재계산 누락 확인)
        List<String> snapshot = snapshot(p);
        List<String> profile = profileRows(p.userId());
        preferenceProfileService.recompute(p.userId(), PreferenceProfileService.COMMON);
        preferenceProfileService.recompute(p.userId(), "friends");
        List<String> recomputed = profileRows(p.userId());
        boolean matches = profile.equals(recomputed);
        if (!matches) {
            List<String> diff = new ArrayList<>(List.of("# 비동기 처리 뒤 프로필", ""));
            diff.addAll(profile);
            diff.addAll(List.of("", "# 같은 행동 이벤트로 다시 계산한 프로필", ""));
            diff.addAll(recomputed);
            Files.write(OUT.resolve("profile-mismatch-" + existing + ".txt"), diff);
        }
        Files.write(OUT.resolve("snapshot-" + existing + ".txt"), snapshot);

        String line = String.join("\t", String.valueOf(existing), String.valueOf(sqls.size()),
                String.valueOf(data.size()), String.valueOf(selects), String.valueOf(inserts), String.valueOf(updates),
                String.valueOf(deletes), String.valueOf(Arrays.stream(fetch).sum()), String.valueOf(fetch[0]),
                String.valueOf(fetch[1]), String.valueOf(fetch[2]), String.valueOf(handlerReads), fmt(ms[RUNS / 2]),
                fmt(ms[0]), fmt(ms[RUNS - 1]), String.valueOf(profile.size()), String.valueOf(matches));
        System.out.println("[bench-result] " + line);
        return line;
    }

    // ---------- 준비 ----------

    private record Prepared(long userId, String token, long tripId, long planId, int version) {
    }

    /** 새 회원(행동 데이터 동의) + 기존 행동 이벤트 existing건(시드 고정) + 그 프로필 + 3일짜리 친구 여행 */
    private Prepared prepare(int existing) throws Exception {
        User user = saveUser("behavior" + (++userSeq) + "@example.com", ConsentType.BEHAVIOR_DATA);
        seedEvents(user.getId(), existing);
        if (existing > 0) {
            for (String key : List.of(PreferenceProfileService.COMMON, "friends", "couple", "kids")) {
                preferenceProfileService.recompute(user.getId(), key);
            }
        }
        String token = token(user);
        long[] trip = createTrip(token, "벤치 여행", TODAY.plusDays(3), TODAY.plusDays(5));
        int version = planVersion(token, trip[0], trip[1]);
        return new Prepared(user.getId(), token, trip[0], trip[1], version);
    }

    /** 분류는 실데이터 콘텐츠를 고르게 뽑아서 실제 분포를 따른다. 종류·동행·시각 분포는 고정 시드 */
    private void seedEvents(long userId, int count) {
        if (count == 0) {
            return;
        }
        Random random = new Random(42);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long[] content = contentPool.get(random.nextInt(contentPool.size()));
            String lcls2 = content[1] < 0 ? null : lcls2Pool.get((int) content[1]);
            int r = random.nextInt(100);
            String type;
            int weight;
            if (r < 60) {
                type = "VIEW";
                weight = 1;
            } else if (r < 75) {
                type = "WISH";
                weight = 3;
            } else if (r < 90) {
                type = "SCHEDULE_SAVE";
                weight = 5;
            } else if (r < 93) {
                type = "CALENDAR";
                weight = 5;
            } else if (r < 96) {
                type = "VISIT_SATISFIED";
                weight = 10;
            } else if (r < 98) {
                type = "VISIT_NEUTRAL";
                weight = 5;
            } else if (r < 99) {
                type = "VISIT_UNSATISFIED";
                weight = -3;
            } else {
                type = "AI_REMOVE";
                weight = -3;
            }
            String companion = null;
            if (!type.equals("VIEW") && !type.equals("WISH")) {
                int c = random.nextInt(4);
                companion = c < 2 ? "friends" : c == 2 ? "couple" : "kids";
            }
            // 0~200일 전 (180일 창 밖도 조금 섞인다)
            LocalDateTime at = NOW.minusSeconds(random.nextInt(200 * 24 * 3600));
            rows.add(new Object[]{userId, content[0], lcls2, type, weight, companion, Timestamp.valueOf(at)});
        }
        jdbcTemplate.batchUpdate("INSERT INTO behavior_events (user_id, content_id, lcls2, event_type, weight, "
                + "companion, trip_id, occurred_at) VALUES (?, ?, ?, ?, ?, ?, NULL, ?)", rows);
    }

    // ---------- 측정 대상 ----------

    private void saveAndWait(Prepared p) throws Exception {
        List<String> items = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            items.add(item(null, planPlaces.get(i), 1 + i / 10, i % 10 + 1));
        }
        savePlan(p.token(), p.tripId(), p.planId(), p.version(), String.join(", ", items)).andExpect(status().isOk());
        awaitBehaviorIdle();
    }

    private void awaitBehaviorIdle() throws InterruptedException {
        ThreadPoolExecutor pool = pool();
        long deadline = System.nanoTime() + 120_000_000_000L;
        while (!(pool.getQueue().isEmpty() && pool.getActiveCount() == 0
                && pool.getTaskCount() == pool.getCompletedTaskCount())) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("behavior 실행기가 2분 안에 비지 않았다");
            }
            Thread.sleep(1);
        }
    }

    private ThreadPoolExecutor pool() {
        return ((ThreadPoolTaskExecutor) behaviorExecutor).getThreadPoolExecutor();
    }

    // ---------- 스냅샷 ----------

    /** id·updated_at은 빼고 비교한다. trip_id는 이 회차 여행이면 TRIP으로 바꾼다 */
    private List<String> snapshot(Prepared p) {
        List<String> lines = new ArrayList<>();
        lines.add("# preference_profiles (profile_key, lcls2, score, signal_count)");
        lines.addAll(profileRows(p.userId()));
        lines.add("# behavior_events 이번 저장분 (content_id, lcls2, event_type, weight, companion, trip_id, occurred_at)");
        lines.addAll(jdbcTemplate.query("""
                SELECT content_id, lcls2, event_type, weight, companion, trip_id, occurred_at FROM behavior_events
                WHERE user_id = ? AND trip_id = ? ORDER BY content_id""", (rs, i) -> String.join("\t",
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getLong(6) == p.tripId() ? "TRIP" : rs.getString(6), rs.getString(7)), p.userId(), p.tripId()));
        lines.add("# behavior_events 회원 전체 행 수");
        lines.add(String.valueOf(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM behavior_events WHERE user_id = ?",
                Long.class, p.userId())));
        lines.add("# content_save_logs (content_id, created_at)");
        lines.addAll(jdbcTemplate.query("""
                SELECT content_id, created_at FROM content_save_logs WHERE user_id = ? ORDER BY content_id""",
                (rs, i) -> rs.getString(1) + "\t" + rs.getString(2), p.userId()));
        return lines;
    }

    private List<String> profileRows(long userId) {
        return jdbcTemplate.query("""
                SELECT profile_key, lcls2, score, signal_count FROM preference_profiles WHERE user_id = ?
                ORDER BY profile_key, lcls2""", (rs, i) -> String.join("\t", rs.getString(1), rs.getString(2),
                rs.getBigDecimal(3).toPlainString(), rs.getString(4)), userId);
    }

    // ---------- 계측 ----------

    /** 실행 중 서버가 받은 SQL 문장 (general_log). 루트 연결 자신의 문장은 뺀다 */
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
                String sql = rs.getString(1).replaceAll("\\s+", " ").trim();
                if (!sql.startsWith("SET GLOBAL general_log")) {
                    sqls.add(sql);
                }
            }
        }
        return sqls;
    }

    /** 테이블별 {COUNT_FETCH, COUNT_INSERT, COUNT_UPDATE, COUNT_DELETE} (이 DB의 테이블만) */
    private Map<String, long[]> tableIo() throws SQLException {
        Map<String, long[]> io = new LinkedHashMap<>();
        try (Statement st = root.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT OBJECT_NAME, COUNT_FETCH, COUNT_INSERT, COUNT_UPDATE, COUNT_DELETE
                FROM performance_schema.table_io_waits_summary_by_table
                WHERE OBJECT_SCHEMA = DATABASE() AND COUNT_STAR > 0 ORDER BY OBJECT_NAME""")) {
            while (rs.next()) {
                io.put(rs.getString(1), new long[]{rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)});
            }
        }
        return io;
    }

    private long globalHandlerReads() throws SQLException {
        long sum = 0;
        try (Statement st = root.createStatement();
             ResultSet rs = st.executeQuery("SHOW GLOBAL STATUS LIKE 'Handler_read%'")) {
            while (rs.next()) {
                sum += rs.getLong(2);
            }
        }
        return sum;
    }

    private static boolean isData(String sql) {
        String s = sql.toLowerCase(Locale.ROOT);
        return (s.startsWith("select") && !s.startsWith("select @@")) || s.startsWith("insert")
                || s.startsWith("update") || s.startsWith("delete");
    }

    private static boolean starts(String sql, String prefix) {
        return sql.toLowerCase(Locale.ROOT).startsWith(prefix);
    }

    private Connection rootConnection() throws SQLException {
        String url;
        try (Connection c = dataSource.getConnection()) {
            url = c.getMetaData().getURL();
        }
        return DriverManager.getConnection(url, "root", "test");
    }

    private void exec(String sql) throws SQLException {
        try (Statement st = root.createStatement()) {
            st.execute(sql);
        }
    }

    private static String fmt(double v) {
        return String.format("%.1f", v);
    }
}
