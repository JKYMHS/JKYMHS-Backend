package com.jkymhs.backend.bench;

import com.jayway.jsonpath.JsonPath;
import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.domain.content.service.ContentLoadContext;
import com.jkymhs.backend.domain.content.service.ContentSource;
import com.jkymhs.backend.domain.popularity.service.PopularityJob;
import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.sql.DataSource;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 포폴 이슈 02 (카탈로그 S1): 인기순 정렬 `popularity_score DESC, name, id`와 인덱스 방향.
 *
 * 실데이터 32,547건 위에서 인기 점수 분포 두 가지로 잰다.
 * - zero: 운영과 같이 전부 0
 * - skewed: 시드 고정. 관광지 1,500개·축제 100개에만 조회 기록을 지프 분포로 만들고 PopularityJob으로 점수를 낸다. 나머지는 0
 *
 * 분포마다: 인기순 목록 1·50·500·마지막 페이지(실제 API 커서) SQL의 Handler_read 합·10회 중앙값·EXPLAIN ANALYZE,
 * AI 후보 풀 쿼리, 다른 정렬·필터 쿼리(회귀 확인), 목록 API 시간(MockMvc, 워밍업 5 + 30회 중앙값·p95).
 * 마지막에 쓰기 비용(인기 점수 갱신, 콘텐츠 첫 적재)을 지금 스키마 그대로 / 같은 모양 인덱스 하나를 더 얹었을 때 잰다.
 *
 * 실행: ./gradlew --no-daemon bench --tests 'com.jkymhs.backend.bench.PopularityIndexBench'
 * 결과: build/bench/02/results.tsv, build/bench/02/explain.txt
 */
@Tag("bench")
class PopularityIndexBench extends TripApiTestSupport {

    private static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "/work/code/project/JKYMHS-Backend/tools/tourapi/data"));
    private static final Path OUT = Path.of("build/bench/02");
    private static final int WARMUP = 5;
    private static final int RUNS = 30;
    private static final long SEED = 20261208L;
    private static final int SKEWED_CONTENTS = 1500;
    private static final int SKEWED_FESTIVALS = 100;
    private static final int TOP_VIEWS = 2000;
    private static final int VIEWERS = 100;
    private static final String LIST_SQL_PREFIX = "SELECT id, event_start_date";

    @Autowired
    private TourCsvImporter importer;

    @Autowired
    private PopularityJob popularityJob;

    @Autowired
    private DataSource dataSource;

    private Connection root;
    private String token;
    private final List<String> lines = new ArrayList<>();

    @FunctionalInterface
    interface Call {
        void run() throws Exception;
    }

    @Test
    void run() throws Exception {
        Files.createDirectories(OUT);
        Files.deleteIfExists(OUT.resolve("explain.txt"));
        importer.importFrom(CSV_DIR);
        root = rootConnection();
        try {
            exec("SET GLOBAL log_output = 'TABLE'");
            env();
            token = token(saveUser("bench02@example.com", ConsentType.BEHAVIOR_DATA));

            measure("zero");
            skewScores();
            measure("skewed");

            writeCost();
        } finally {
            Files.write(OUT.resolve("results.tsv"), lines);
            exec("SET GLOBAL general_log = 'OFF'");
            root.close();
        }
    }

    // ---------- 분포별 읽기 ----------

    private void measure(String dist) throws Exception {
        long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0", Long.class);
        int lastPage = (int) ((total - 1) / 20) + 1;
        int[] pages = {1, 50, 500, lastPage};
        Map<Integer, String> cursors = cursorsAt("popular", pages);
        for (int page : pages) {
            String cursor = cursors.get(page);
            String sql = listSql(listRequest("popular", cursor));
            query(dist, "인기순 " + page + "페이지 keyset", sql);
        }
        Map<Integer, String> nameCursors = cursorsAt("name", new int[]{1, 500});
        for (int page : new int[]{1, 500}) {
            query(dist, "이름순 " + page + "페이지 keyset", listSql(listRequest("name", nameCursors.get(page))));
        }

        List<String> poolSqls = capture(() -> contentService.findCandidatePool(List.of(seoulId),
                TODAY.plusDays(3), TODAY.plusDays(5), 200));
        int n = 0;
        for (String sql : poolSqls) {
            if (isContentsSelect(sql)) {
                query(dist, "AI 후보 풀 (서울, 200개) #" + (++n), sql);
            }
        }

        // 다른 정렬·필터가 나빠지지 않았는지 (ReadApiBench와 같은 요청)
        scanApi(dist, "목록 관광지 서울", get("/api/contents").param("tab", "place")
                .param("regionId", String.valueOf(seoulId)));
        scanApi(dist, "목록 관광지 검색어 '해수욕장'", get("/api/contents").param("tab", "place").param("q", "해수욕장"));
        scanApi(dist, "목록 관광지 칩 지금 영업 중", get("/api/contents").param("tab", "place").param("chip", "open_now"));
        scanApi(dist, "목록 관광지 지도 범위(서울)", get("/api/contents").param("tab", "place")
                .param("bbox", "37.42,126.76,37.70,127.18"));
        scanApi(dist, "목록 축제 최신순", get("/api/contents").param("tab", "festival"));
        scanApi(dist, "목록 축제 인기순", get("/api/contents").param("tab", "festival").param("sort", "popular"));
        scanApi(dist, "목록 축제 칩 인기 800+", get("/api/contents").param("tab", "festival").param("chip", "popular800"));
        scanApi(dist, "자동완성 '해수'", get("/api/contents/autocomplete").param("q", "해수").param("tab", "place"));
        scanApi(dist, "주변 식당 1km", get("/api/contents/nearby").param("type", "RESTAURANT")
                .param("lat", "37.5796").param("lng", "126.9770"));

        for (int page : new int[]{1, 50, 500}) {
            String cursor = cursors.get(page);
            api(dist, "API 인기순 " + page + "페이지", () -> ok(listRequest("popular", cursor)));
        }
        api(dist, "API 이름순 1페이지", () -> ok(listRequest("name", null)));
    }

    /** 시드 고정 치우친 분포: 관광지·축제를 섞어 앞 1,500개·100개에 rank^-0.9 비율로 조회 기록을 만들고 PopularityJob을 돌린다. */
    private void skewScores() throws Exception {
        List<Long> attractions = new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT id FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0 ORDER BY id", Long.class));
        Collections.shuffle(attractions, new Random(SEED));
        List<Long> viewers = new ArrayList<>();
        for (int u = 0; u < VIEWERS; u++) {
            viewers.add(saveUser("viewer02-" + u + "@example.com").getId());
        }
        List<Long> festivals = new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT id FROM contents WHERE content_type = 'FESTIVAL' AND is_deleted = 0 ORDER BY id", Long.class));
        Collections.shuffle(festivals, new Random(SEED));
        List<Object[]> rows = new ArrayList<>();
        addViews(rows, viewers, attractions.subList(0, SKEWED_CONTENTS));
        addViews(rows, viewers, festivals.subList(0, SKEWED_FESTIVALS));
        jdbcTemplate.batchUpdate("INSERT IGNORE INTO content_views (user_id, content_id, view_date, created_at) "
                + "VALUES (?, ?, ?, ?)", rows);
        int scored = popularityJob.run();
        Map<String, Object> s = jdbcTemplate.queryForMap("""
                SELECT COUNT(*) AS attractions, SUM(popularity_score > 0) AS nonzero,
                       COUNT(DISTINCT popularity_score) AS distinct_scores, MAX(popularity_score) AS max_score
                FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0""");
        List<Integer> nonzero = jdbcTemplate.queryForList("""
                SELECT popularity_score FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0
                  AND popularity_score > 0 ORDER BY popularity_score""", Integer.class);
        String line = String.join("\t", "DIST", "skewed", "조회 기록 " + rows.size() + "건", "점수 계산 " + scored + "개",
                "관광지 " + s.get("attractions") + " 중 점수>0 " + s.get("nonzero"),
                "서로 다른 점수 " + s.get("distinct_scores"), "최대 " + s.get("max_score"),
                "점수>0 중앙값 " + nonzero.get(nonzero.size() / 2), "최소 " + nonzero.get(0));
        record(line);
    }

    /** i번째(1부터) 콘텐츠에 round(2000 / i^0.9)회(최소 1) 조회 기록. 회원 100명 × 최근 날짜로 겹치지 않게 나눈다 */
    private static void addViews(List<Object[]> rows, List<Long> viewers, List<Long> ranked) {
        for (int r = 1; r <= ranked.size(); r++) {
            long contentId = ranked.get(r - 1);
            int views = Math.max(1, (int) Math.round(TOP_VIEWS / Math.pow(r, 0.9)));
            for (int k = 0; k < views; k++) {
                LocalDate day = TODAY.minusDays(k / VIEWERS);
                rows.add(new Object[]{viewers.get(k % VIEWERS), contentId, day, LocalDateTime.of(day, LocalTime.NOON)});
            }
        }
    }

    // ---------- 쓰기 비용 ----------

    private void writeCost() throws Exception {
        writeRound("지금 스키마");
        exec("CREATE INDEX idx_bench_extra ON contents (content_type, is_deleted, popularity_score DESC, name, id)");
        try {
            writeRound("같은 모양 인덱스 +1");
        } finally {
            exec("DROP INDEX idx_bench_extra ON contents");
        }
    }

    private void writeRound(String label) throws Exception {
        record("WRITE\t" + label + "\t인덱스 " + indexes());
        // 인기 점수 갱신: 매번 0으로 되돌린 뒤 1,500개를 다시 쓴다
        timed(label + " / 인기 점수 배치(PopularityJob)", 2, 5, popularityJob::run);

        Object parsed = ReflectionTestUtils.invokeMethod(importer, "readContents", CSV_DIR.resolve("contents.csv"));
        List<ContentSource> all = ReflectionTestUtils.invokeMethod(parsed, "sources");
        List<ContentSource> sources = all.stream().filter(src -> src.skipReason() == null).toList();
        ContentLoadContext context = contentService.loadContext();
        double[] ms = new double[5];
        for (int i = 0; i < 2 + ms.length; i++) {
            truncateContents();
            long start = System.nanoTime();
            for (int from = 0; from < sources.size(); from += 1000) {
                contentService.upsert(sources.subList(from, Math.min(from + 1000, sources.size())), context);
            }
            if (i >= 2) {
                ms[i - 2] = (System.nanoTime() - start) / 1_000_000.0;
            }
        }
        Arrays.sort(ms);
        record(String.join("\t", "WRITE", label + " / 콘텐츠 첫 적재 " + sources.size() + "건(upsert 1000건씩)",
                "중앙값 " + fmt(ms[2]) + " ms", "최소 " + fmt(ms[0]), "최대 " + fmt(ms[4])));
        // 다음 라운드 인기 점수 배치가 같은 조건이 되게 점수를 다시 만든다 (조회 기록은 그대로 남아 있다)
        popularityJob.run();
    }

    private void timed(String name, int warmup, int runs, Call call) throws Exception {
        double[] ms = new double[runs];
        for (int i = 0; i < warmup + runs; i++) {
            long start = System.nanoTime();
            call.run();
            if (i >= warmup) {
                ms[i - warmup] = (System.nanoTime() - start) / 1_000_000.0;
            }
        }
        Arrays.sort(ms);
        record(String.join("\t", "WRITE", name, "중앙값 " + fmt(ms[runs / 2]) + " ms", "최소 " + fmt(ms[0]),
                "최대 " + fmt(ms[runs - 1])));
    }

    private void truncateContents() {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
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

    // ---------- 측정 도우미 ----------

    private void query(String dist, String name, String sql) throws Exception {
        long[] stats = readStats(sql);
        record(String.join("\t", "QUERY", dist, name, String.valueOf(stats[0]), fmt(stats[1] / 1000.0)));
        writeAppend("### [" + dist + "] " + name + "\n" + sql + "\n" + explainAnalyze(sql) + "\n");
    }

    private void scanApi(String dist, String name, MockHttpServletRequestBuilder request) throws Exception {
        List<String> sqls = capture(() -> ok(auth(request, token)));
        int n = 0;
        for (String sql : sqls) {
            if (isContentsSelect(sql)) {
                query(dist, name + " #" + (++n), sql);
            }
        }
    }

    private void api(String dist, String name, Call call) throws Exception {
        for (int i = 0; i < WARMUP; i++) {
            call.run();
        }
        List<String> sqls = capture(call);
        double[] ms = new double[RUNS];
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            call.run();
            ms[i] = (System.nanoTime() - start) / 1_000_000.0;
        }
        Arrays.sort(ms);
        record(String.join("\t", "API", dist, name, fmt(ms[RUNS / 2]), fmt(ms[(int) Math.ceil(RUNS * 0.95) - 1]),
                String.valueOf(sqls.size())));
    }

    private MockHttpServletRequestBuilder listRequest(String sort, String cursor) {
        MockHttpServletRequestBuilder req = get("/api/contents").param("tab", "place").param("sort", sort);
        if (cursor != null) {
            req.param("cursor", cursor);
        }
        return auth(req, token);
    }

    private String listSql(MockHttpServletRequestBuilder request) throws Exception {
        return capture(() -> ok(request)).stream().filter(s -> s.startsWith(LIST_SQL_PREFIX)).findFirst()
                .orElseThrow();
    }

    /** API로 앞에서부터 넘겨 가며 해당 페이지를 여는 커서를 모은다 (1페이지는 null) */
    private Map<Integer, String> cursorsAt(String sort, int[] pages) throws Exception {
        int max = Arrays.stream(pages).max().orElseThrow();
        Map<Integer, String> cursors = new HashMap<>();
        String cursor = null;
        for (int p = 1; p <= max; p++) {
            for (int want : pages) {
                if (want == p) {
                    cursors.put(p, cursor);
                }
            }
            if (p == max) {
                break;
            }
            MvcResult result = mockMvc.perform(listRequest(sort, cursor)).andExpect(status().isOk()).andReturn();
            cursor = JsonPath.read(result.getResponse().getContentAsString(), "$.nextCursor");
        }
        return cursors;
    }

    /** 한 번 실행에 나간 SQL (general_log). 루트 연결 자신의 문장은 뺀다. */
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

    /** {읽은 행 수(Handler_read_* 합), 실행 시간 중앙값 µs (10회)} */
    private long[] readStats(String sql) throws SQLException {
        try (Statement st = root.createStatement()) {
            st.execute("FLUSH STATUS");
            drain(st, sql);
            long rowsRead = 0;
            try (ResultSet rs = st.executeQuery("SHOW SESSION STATUS LIKE 'Handler_read%'")) {
                while (rs.next()) {
                    rowsRead += rs.getLong(2);
                }
            }
            long[] us = new long[10];
            for (int i = 0; i < us.length; i++) {
                long start = System.nanoTime();
                drain(st, sql);
                us[i] = (System.nanoTime() - start) / 1000;
            }
            Arrays.sort(us);
            return new long[]{rowsRead, us[us.length / 2]};
        }
    }

    private static void drain(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                // 결과를 끝까지 읽는다
            }
        }
    }

    private String explainAnalyze(String sql) throws SQLException {
        try (Statement st = root.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN ANALYZE " + sql)) {
            StringBuilder sb = new StringBuilder();
            while (rs.next()) {
                sb.append(rs.getString(1)).append('\n');
            }
            return sb.toString();
        }
    }

    private String indexes() throws SQLException {
        Map<String, List<String>> byName = new LinkedHashMap<>();
        try (Statement st = root.createStatement();
             ResultSet rs = st.executeQuery("SELECT index_name, column_name, collation FROM information_schema.statistics "
                     + "WHERE table_schema = DATABASE() AND table_name = 'contents' ORDER BY index_name, seq_in_index")) {
            while (rs.next()) {
                String col = rs.getString(2) + ("D".equals(rs.getString(3)) ? " DESC" : "");
                byName.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(col);
            }
        }
        List<String> parts = new ArrayList<>();
        byName.forEach((name, cols) -> parts.add(name + "(" + String.join(", ", cols) + ")"));
        return parts.size() + "개 " + String.join(" ", parts);
    }

    private void ok(MockHttpServletRequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().is2xxSuccessful());
    }

    private static boolean isContentsSelect(String sql) {
        String s = sql.toLowerCase(Locale.ROOT);
        return s.startsWith("select") && !s.startsWith("select @@") && s.contains("from contents");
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

    private void env() throws SQLException {
        try (Statement st = root.createStatement();
             ResultSet rs = st.executeQuery("SELECT (SELECT COUNT(*) FROM contents), "
                     + "(SELECT COUNT(*) FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0), "
                     + "(SELECT COUNT(*) FROM contents WHERE content_type = 'FESTIVAL' AND is_deleted = 0), VERSION()")) {
            rs.next();
            record("ENV\tcontents=" + rs.getLong(1) + " attraction=" + rs.getLong(2) + " festival=" + rs.getLong(3)
                    + " mysql=" + rs.getString(4) + " today=" + TODAY);
        }
        record("ENV\t인덱스 " + indexes());
    }

    private void record(String line) {
        System.out.println("[bench-02] " + line);
        lines.add(line);
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }

    private static void writeAppend(String text) {
        try {
            Files.writeString(OUT.resolve("explain.txt"), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
