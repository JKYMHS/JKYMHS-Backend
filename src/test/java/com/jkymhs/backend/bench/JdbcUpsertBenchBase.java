package com.jkymhs.backend.bench;

import com.jkymhs.backend.domain.content.service.ContentLoadContext;
import com.jkymhs.backend.domain.content.service.ContentSource;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * B·C: 지금 운영 코드 경로(ContentService.upsert, 1000건씩 트랜잭션 하나) 그대로. TourCsvImporter와 같은 방식으로 부른다.
 * 재적재는 회차마다 tour_modified_at을 하루씩 밀어서 모든 행이 실제로 바뀌게 한다.
 */
abstract class JdbcUpsertBenchBase extends LoadBenchSupport {

    abstract String label();

    @Test
    void run() {
        printEnvironment();
        List<ContentSource> sources = prepareReferenceDataAndSources();
        ContentLoadContext context = contentService.loadContext();
        long rows = sources.size();

        bench(label() + " / first-load", 2, 5, rows, i -> {
            truncateContents();
            return () -> upsertAll(sources, context);
        });

        bench(label() + " / reload", 2, 5, rows, i -> {
            List<ContentSource> shifted = sources.stream().map(s -> shift(s, i + 1)).toList();
            return () -> upsertAll(shifted, context);
        });
    }

    private void upsertAll(List<ContentSource> sources, ContentLoadContext context) {
        for (List<ContentSource> chunk : chunks(sources)) {
            contentService.upsert(chunk, context);
        }
    }

    private static ContentSource shift(ContentSource s, int days) {
        return new ContentSource(s.id(), s.contentType(), s.tourContentTypeId(), s.name(), s.address(), s.latitude(),
                s.longitude(), s.ldongRegnCd(), s.ldongSignguCd(), s.lcls1(), s.lcls2(), s.lcls3(), s.thumbnailUrl(),
                s.tel(), s.eventStartDate(), s.eventEndDate(),
                s.tourModifiedAt() == null ? null : s.tourModifiedAt().plusDays(days));
    }
}
