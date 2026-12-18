package com.jkymhs.backend.domain.content.service;

import java.util.List;

// commonFetched=false면 소개글(detailCommon2)은 못 받은 것이라 저장된 소개글·홈페이지를 건드리지 않는다
public record TourDetail(
        String overview,
        String homepage,
        TourIntro intro,
        List<String> imageUrls,
        Boolean petAllowed,
        boolean commonFetched
) {

    public TourDetail {
        if (!commonFetched && (overview != null || homepage != null)) {
            throw new IllegalArgumentException("소개글을 못 받았으면 overview·homepage는 비어 있어야 합니다");
        }
    }

    public TourDetail(String overview, String homepage, TourIntro intro, List<String> imageUrls, Boolean petAllowed) {
        this(overview, homepage, intro, imageUrls, petAllowed, true);
    }

    public static TourDetail withoutCommon(TourIntro intro, List<String> imageUrls, Boolean petAllowed) {
        return new TourDetail(null, null, intro, imageUrls, petAllowed, false);
    }
}
