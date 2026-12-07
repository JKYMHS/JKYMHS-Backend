package com.jkymhs.backend.domain.content.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Getter
@Entity
@Table(name = "content_details")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ContentDetail {

    @Id
    @Column(name = "content_id")
    private Long contentId;

    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "content_id")
    private Content content;

    @Column(columnDefinition = "text")
    private String overview;

    @Column(length = 500)
    private String homepage;

    @Column(length = 500)
    private String fee;

    @Column(length = 100)
    private String contact;

    private String host;

    @Column(name = "age_limit", length = 100)
    private String ageLimit;

    @Column(name = "event_program", columnDefinition = "text")
    private String eventProgram;

    @Column(name = "fetched_at")
    private LocalDateTime fetchedAt;

    // 동기화 배치는 이 값만 고친다. fetched_at을 채우면 상세 화면이 사진·반려동물 정보를 7일 동안 받지 않는다
    @Column(name = "overview_fetched_at")
    private LocalDateTime overviewFetchedAt;
}
