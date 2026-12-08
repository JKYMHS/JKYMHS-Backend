package com.jkymhs.backend.bench;

import com.jayway.jsonpath.JsonPath;
import com.jkymhs.backend.domain.content.batch.TourCsvImporter;
import com.jkymhs.backend.domain.popularity.service.PopularityJob;
import com.jkymhs.backend.domain.trip.TripApiTestSupport;
import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.domain.user.entity.User;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 포트폴리오용 현재 성능 기준선 (코드는 고치지 않고 지금 상태만 잰다. bench/portfolio 전용).
 *
 * 실데이터 32,547건 + 더미 회원·여행·찜·조회 기록 위에서:
 * 1) API별 처리 시간(MockMvc, 네트워크 제외)과 요청 한 번에 나가는 SQL 수 (MySQL general_log로 센다)
 * 2) 그 SQL을 그대로 EXPLAIN ANALYZE + 읽은 행 수(Handler_read_*), 보조 인덱스를 무시했을 때와 비교
 * 3) 목록 깊은 페이지: OFFSET 방식 SQL과 지금의 커서(keyset) SQL 비교
 * 4) 여행 목록: 여행 1·10·30개일 때 SQL 수 (N+1이면 여행 수에 비례해 늘어난다)
 * 5) 인기 점수 배치 실행 시간
 */
@Tag("bench")
class ReadApiBench extends TripApiTestSupport {

    private static final Path CSV_DIR = Path.of(System.getProperty("bench.csvDir",
            "/work/code/project/JKYMHS-Backend/tools/tourapi/data"));
    private static final Path OUT = Path.of("build/bench");
    private static final int WARMUP = 5;
    private static final int RUNS = 30;
    private static final String IGNORE_ALL = "IGNORE INDEX (idx_contents_type_sido_dates, idx_contents_type_region, "
            + "idx_contents_type_popularity_desc, idx_contents_type_name, idx_contents_type_lat_lng, idx_contents_lcls3)";

    @Autowired
    private TourCsvImporter importer;

    @Autowired
    private PopularityJob popularityJob;

    @Autowired
    private DataSource dataSource;

    private Connection root;
    private final List<String> apiLines = new ArrayList<>();
    private final List<String> scanLines = new ArrayList<>();

    @FunctionalInterface
    interface Call {
        void run() throws Exception;
    }

    @Test
    void run() throws Exception {
        Files.createDirectories(OUT.resolve("sql"));
        Files.deleteIfExists(OUT.resolve("explain.txt"));
        importer.importFrom(CSV_DIR);
        root = rootConnection();
        try {
            exec("SET GLOBAL log_output = 'TABLE'");
            env();

            // ---------- 더미 회원·여행·찜 ----------
            User user = saveUser("bench@example.com", ConsentType.BEHAVIOR_DATA);
            String token = token(user);
            List<Long> seoulPlaces = jdbcTemplate.queryForList("""
                    SELECT id FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0
                      AND sido_region_id = ? ORDER BY id LIMIT 300""", Long.class, seoulId);
            long[] firstTrip = null;
            for (int t = 0; t < 10; t++) {
                long[] trip = tripWithPlan(token, "여행 " + t, TODAY.plusDays(3 + t * 3L), seoulPlaces, t);
                if (firstTrip == null) {
                    firstTrip = trip;
                }
            }
            for (int w = 0; w < 30; w++) {
                mockMvc.perform(auth(post("/api/wishes/{id}", seoulPlaces.get(200 + w)), token))
                        .andExpect(status().is2xxSuccessful());
            }
            long detailId = seoulPlaces.get(0);
            long tripId = firstTrip[0];
            long planId = firstTrip[1];
            String lookupIds = seoulPlaces.subList(0, 20).stream().map(String::valueOf)
                    .collect(Collectors.joining(","));
            String deepCursor = cursorAtPage(token, "place", "popular", 50);

            // ---------- 1·2) API ----------
            api("GET /api/regions", () -> ok(get("/api/regions")));
            api("GET /api/categories?tab=place", () -> ok(get("/api/categories").param("tab", "place")));
            api("목록 관광지 인기순 1페이지", () -> ok(auth(get("/api/contents").param("tab", "place"), token)));
            api("목록 관광지 인기순 50페이지(커서)", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("cursor", deepCursor), token)));
            api("목록 관광지 이름순", () -> ok(auth(get("/api/contents").param("tab", "place").param("sort", "name"), token)));
            api("목록 관광지 서울", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("regionId", String.valueOf(seoulId)), token)));
            api("목록 관광지 검색어 '해수욕장'", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("q", "해수욕장"), token)));
            api("목록 관광지 칩 지금 영업 중", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("chip", "open_now"), token)));
            api("목록 관광지 칩 궁·마을", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("chip", "palace_village"), token)));
            api("목록 관광지 지도 범위(서울)", () -> ok(auth(get("/api/contents").param("tab", "place")
                    .param("bbox", "37.42,126.76,37.70,127.18"), token)));
            api("목록 축제 최신순", () -> ok(auth(get("/api/contents").param("tab", "festival"), token)));
            api("자동완성 '해수'", () -> ok(get("/api/contents/autocomplete").param("q", "해수").param("tab", "place")));
            api("주변 식당 1km", () -> ok(get("/api/contents/nearby").param("type", "RESTAURANT")
                    .param("lat", "37.5796").param("lng", "126.9770")));
            api("장소 상세", () -> ok(auth(get("/api/contents/{id}", detailId), token)));
            api("상세 주변 추천", () -> ok(get("/api/contents/{id}/nearby-picks", detailId)));
            api("장소 20개 조회(lookup)", () -> ok(auth(get("/api/contents/lookup").param("ids", lookupIds), token)));
            api("찜 목록 (30개)", () -> ok(auth(get("/api/wishes").param("tab", "place"), token)));
            api("여행 목록 (10개)", () -> ok(auth(get("/api/trips"), token)));
            api("여행 상세", () -> ok(auth(get("/api/trips/{id}", tripId), token)));
            api("일정안 상세 (장소 5개)", () -> ok(auth(get("/api/trips/{t}/plans/{p}", tripId, planId), token)));
            api("내 정보", () -> ok(auth(get("/api/members/me"), token)));
            api("AI 후보 풀 조회 (서울, 200개)", () -> contentService.findCandidatePool(List.of(seoulId),
                    TODAY.plusDays(3), TODAY.plusDays(5), 200));

            // ---------- 3) OFFSET vs 커서 ----------
            offsetVsKeyset(token, "popular");
            offsetVsKeyset(token, "name");

            // ---------- 4) 여행 수에 따른 SQL 수 ----------
            tripListScaling();

            // ---------- 5) 인기 점수 배치 ----------
            popularityBatch(seoulPlaces);
        } finally {
            write("api-results.tsv", apiLines);
            write("scan-results.tsv", scanLines);
            exec("SET GLOBAL general_log = 'OFF'");
            root.close();
        }
    }

    // ---------- 측정 ----------

    private void api(String name, Call call) throws Exception {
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
        long selects = sqls.stream().filter(ReadApiBench::isDataSelect).count();
        String line = String.join("\t", name, fmt(ms[RUNS / 2]), fmt(ms[(int) Math.ceil(RUNS * 0.95) - 1]),
                String.valueOf(sqls.size()), String.valueOf(selects));
        System.out.println("[bench-api] " + line);
        apiLines.add(line);
        write("sql/" + slug(name) + ".sql", sqls);
        int n = 0;
        for (String sql : sqls) {
            if (isDataSelect(sql) && sql.toLowerCase(Locale.ROOT).contains("from contents")) {
                scan(name + " #" + (++n), sql);
            }
        }
    }

    /** 요청 한 번에 나간 SQL 문장 (general_log). 루트 연결 자신의 문장은 뺀다. */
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

    /** 같은 SQL을 인덱스 그대로 / 보조 인덱스 무시로 실행해 읽은 행 수와 시간을 비교한다. */
    private void scan(String name, String sql) throws SQLException {
        String noIndex = ignoreIndexes(sql);
        long[] with = readStats(sql);
        long[] without = noIndex == null ? new long[]{-1, -1} : readStats(noIndex);
        String line = String.join("\t", name, String.valueOf(with[0]), fmt(with[1] / 1000.0),
                String.valueOf(without[0]), fmt(without[1] / 1000.0));
        System.out.println("[bench-scan] " + line);
        scanLines.add(line);
        writeAppend("explain.txt", "### " + name + "\n" + sql + "\n" + explainAnalyze(sql) + "\n");
    }

    /** {읽은 행 수(Handler_read_* 합), 실행 시간 중앙값 µs (10회)} */
    private long[] readStats(String sql) throws SQLException {
        long rowsRead;
        try (Statement st = root.createStatement()) {
            st.execute("FLUSH STATUS");
            drain(st, sql);
            rowsRead = handlerReads(st);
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

    private static long handlerReads(Statement st) throws SQLException {
        long sum = 0;
        try (ResultSet rs = st.executeQuery("SHOW SESSION STATUS LIKE 'Handler_read%'")) {
            while (rs.next()) {
                sum += rs.getLong(2);
            }
        }
        return sum;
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

    private static final Pattern FROM_CONTENTS = Pattern.compile("(?i)\\bfrom contents( (?!where|order|limit|join|ignore)[a-z0-9_]+)?");

    private static String ignoreIndexes(String sql) {
        Matcher m = FROM_CONTENTS.matcher(sql);
        if (!m.find()) {
            return null;
        }
        return sql.substring(0, m.end()) + " " + IGNORE_ALL + sql.substring(m.end());
    }

    // ---------- 3) OFFSET vs 커서 ----------

    private void offsetVsKeyset(String token, String sort) throws Exception {
        long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0", Long.class);
        int lastPage = (int) ((total - 1) / 20) + 1;
        List<String> page1 = capture(() -> ok(auth(get("/api/contents").param("tab", "place").param("sort", sort), token)));
        String firstSql = page1.stream().filter(s -> s.startsWith("SELECT id, event_start_date")).findFirst()
                .orElseThrow();
        for (int page : new int[]{50, 500, lastPage}) {
            String cursor = cursorAtPage(token, "place", sort, page);
            List<String> sqls = capture(() -> ok(auth(get("/api/contents").param("tab", "place").param("sort", sort)
                    .param("cursor", cursor), token)));
            String keyset = sqls.stream().filter(s -> s.startsWith("SELECT id, event_start_date")).findFirst()
                    .orElseThrow();
            String offset = firstSql.replaceFirst("LIMIT 21$", "LIMIT 21 OFFSET " + (page - 1) * 20L);
            long[] k = readStats(keyset);
            long[] o = readStats(offset);
            String line = String.join("\t", sort + " 페이지 " + page + " (offset " + (page - 1) * 20L + ")",
                    "keyset", String.valueOf(k[0]), fmt(k[1] / 1000.0), "offset", String.valueOf(o[0]),
                    fmt(o[1] / 1000.0));
            System.out.println("[bench-page] " + line);
            scanLines.add("PAGE\t" + line);
            writeAppend("explain.txt", "### " + sort + " page " + page + " keyset\n" + keyset + "\n" + explainAnalyze(keyset)
                    + "\n### " + sort + " page " + page + " offset\n" + offset + "\n" + explainAnalyze(offset) + "\n");
        }
    }

    private String cursorAtPage(String token, String tab, String sort, int page) throws Exception {
        String cursor = null;
        for (int p = 1; p < page; p++) {
            MockHttpServletRequestBuilder req = get("/api/contents").param("tab", tab).param("sort", sort);
            if (cursor != null) {
                req.param("cursor", cursor);
            }
            MvcResult result = mockMvc.perform(auth(req, token)).andExpect(status().isOk()).andReturn();
            cursor = JsonPath.read(result.getResponse().getContentAsString(), "$.nextCursor");
        }
        return cursor;
    }

    // ---------- 4) 여행 수 ----------

    private void tripListScaling() throws Exception {
        List<Long> places = jdbcTemplate.queryForList("""
                SELECT id FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0
                  AND sido_region_id = ? ORDER BY id LIMIT 300""", Long.class, seoulId);
        for (int count : new int[]{1, 10, 30}) {
            String token = token(saveUser("trips" + count + "@example.com", ConsentType.BEHAVIOR_DATA));
            for (int t = 0; t < count; t++) {
                tripWithPlan(token, "여행 " + t, TODAY.plusDays(3 + t * 3L), places, t);
            }
            for (int i = 0; i < WARMUP; i++) {
                ok(auth(get("/api/trips").param("size", "50"), token));
            }
            List<String> sqls = capture(() -> ok(auth(get("/api/trips").param("size", "50"), token)));
            long selects = sqls.stream().filter(ReadApiBench::isDataSelect).count();
            String line = "TRIPS\t여행 " + count + "개\t" + sqls.size() + "\t" + selects;
            System.out.println("[bench-trips] " + line);
            scanLines.add(line);
            write("sql/trips-" + count + ".sql", sqls);
        }
    }

    private long[] tripWithPlan(String token, String title, LocalDate start, List<Long> places, int seed)
            throws Exception {
        long[] trip = createTrip(token, title, start, start.plusDays(1));
        int version = planVersion(token, trip[0], trip[1]);
        List<String> items = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            items.add(item(null, places.get((seed * 5 + i) % places.size()), 1 + i / 3, i % 3 + 1));
        }
        savePlan(token, trip[0], trip[1], version, String.join(", ", items)).andExpect(status().isOk());
        return trip;
    }

    // ---------- 5) 인기 점수 배치 ----------

    private void popularityBatch(List<Long> seoulPlaces) throws Exception {
        List<Long> contentIds = jdbcTemplate.queryForList(
                "SELECT id FROM contents WHERE is_deleted = 0 ORDER BY id LIMIT 5000", Long.class);
        List<Object[]> rows = new ArrayList<>();
        for (int u = 0; u < 50; u++) {
            long userId = saveUser("viewer" + u + "@example.com").getId();
            for (int v = 0; v < 400; v++) {
                long contentId = contentIds.get((u * 97 + v * 13) % contentIds.size());
                LocalDate day = TODAY.minusDays(v % 28);
                rows.add(new Object[]{userId, contentId, day, LocalDateTime.of(day, java.time.LocalTime.NOON)});
            }
        }
        jdbcTemplate.batchUpdate("INSERT IGNORE INTO content_views (user_id, content_id, view_date, created_at) "
                + "VALUES (?, ?, ?, ?)", rows);
        long views = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM content_views", Long.class);
        popularityJob.run();
        List<String> sqls = capture(popularityJob::run);
        double[] ms = new double[5];
        int scored = 0;
        for (int i = 0; i < ms.length; i++) {
            long start = System.nanoTime();
            scored = popularityJob.run();
            ms[i] = (System.nanoTime() - start) / 1_000_000.0;
        }
        Arrays.sort(ms);
        String line = "POPULARITY\t조회 기록 " + views + "건\t점수 계산 " + scored + "개\t" + fmt(ms[2]) + " ms\tSQL "
                + sqls.size();
        System.out.println("[bench-pop] " + line);
        scanLines.add(line);
        write("sql/popularity.sql", sqls);
    }

    // ---------- 도우미 ----------

    private void ok(MockHttpServletRequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().is2xxSuccessful());
    }

    private static boolean isDataSelect(String sql) {
        String s = sql.toLowerCase(Locale.ROOT);
        return s.startsWith("select") && !s.startsWith("select @@");
    }

    private Connection rootConnection() throws SQLException {
        String url;
        try (Connection c = dataSource.getConnection()) {
            url = c.getMetaData().getURL();
        }
        Connection connection = DriverManager.getConnection(url, "root", "test");
        return connection;
    }

    private void exec(String sql) throws SQLException {
        try (Statement st = root.createStatement()) {
            st.execute(sql);
        }
    }

    private void env() throws SQLException {
        List<String> lines = new ArrayList<>();
        try (Statement st = root.createStatement();
             ResultSet rs = st.executeQuery("SELECT (SELECT COUNT(*) FROM contents), "
                     + "(SELECT COUNT(*) FROM contents WHERE content_type = 'ATTRACTION' AND is_deleted = 0), "
                     + "(SELECT COUNT(*) FROM contents WHERE content_type = 'FESTIVAL' AND is_deleted = 0), VERSION()")) {
            rs.next();
            lines.add("contents=" + rs.getLong(1) + " attraction=" + rs.getLong(2) + " festival=" + rs.getLong(3)
                    + " mysql=" + rs.getString(4) + " today=" + TODAY);
        }
        System.out.println("[bench-env] " + lines);
        write("read-env.txt", lines);
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }

    private static String slug(String name) {
        return name.replaceAll("[^0-9A-Za-z가-힣]+", "_");
    }

    private static void write(String file, List<String> lines) {
        try {
            Files.write(OUT.resolve(file), lines);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeAppend(String file, String text) {
        try {
            Files.writeString(OUT.resolve(file), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
