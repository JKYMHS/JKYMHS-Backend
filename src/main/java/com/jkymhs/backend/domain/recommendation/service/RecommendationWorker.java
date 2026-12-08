package com.jkymhs.backend.domain.recommendation.service;

import com.jkymhs.backend.domain.behavior.service.PreferenceProfileService;
import com.jkymhs.backend.domain.behavior.service.ProfileView;
import com.jkymhs.backend.domain.content.entity.IoType;
import com.jkymhs.backend.domain.content.service.ContentSnapshot;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseClient;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseException;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseRequest;
import com.jkymhs.backend.domain.recommendation.client.ai.AiCourseResponse;
import com.jkymhs.backend.domain.recommendation.dto.response.CourseResponse;
import com.jkymhs.backend.domain.recommendation.entity.FailureReason;
import com.jkymhs.backend.domain.recommendation.entity.MealType;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationRequest;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationRequestRegion;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationRequiredPlace;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationStatus;
import com.jkymhs.backend.domain.recommendation.entity.RecommendationStep;
import com.jkymhs.backend.domain.recommendation.repository.RecommendationRequestRegionRepository;
import com.jkymhs.backend.domain.recommendation.repository.RecommendationRequestRepository;
import com.jkymhs.backend.domain.recommendation.repository.RecommendationRequiredPlaceRepository;
import com.jkymhs.backend.domain.route.service.LatLng;
import com.jkymhs.backend.domain.user.entity.Pace;
import com.jkymhs.backend.domain.user.service.EffectivePreference;
import com.jkymhs.backend.domain.user.service.PreferenceService;
import com.jkymhs.backend.global.model.Companion;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class RecommendationWorker {
    static final int COURSES = 3;
    static final int MIN_CANDIDATES_PER_DAY = 2;
    private static final int TOP_PROFILE_CATEGORIES = 5;
    // AI를 한 번 부르려면 마감까지 최소 이만큼은 남아 있어야 한다 (첫 요청·재요청 모두)
    static final Duration MIN_AI_TIME = Duration.ofSeconds(2);

    private final RecommendationRequestRepository requestRepository;
    private final RecommendationRequestRegionRepository regionRepository;
    private final RecommendationRequiredPlaceRepository requiredPlaceRepository;
    private final CandidateService candidateService;
    private final CourseValidator courseValidator;
    private final FallbackCourseBuilder fallbackCourseBuilder;
    private final CourseAssembler courseAssembler;
    private final RecommendationResultStore resultStore;
    // 테스트가 AI 응답을 바꿔 끼우려고 final 아님
    @NonNull
    private AiCourseClient aiCourseClient;
    private final PreferenceService preferenceService;
    private final PreferenceProfileService preferenceProfileService;
    private final RecommendationProperties properties;
    private final Clock clock;

    public void run(Long requestId) {
        try {
            RecommendationRequest request = requestRepository.findById(requestId).orElse(null);
            if (request == null || request.getStatus() != RecommendationStatus.PENDING) {
                return;
            }
            // 마감은 실행 시작이 아니라 접수 시각 기준이다 (실행기 큐에서 기다린 시간도 약속한 시간 안에 든다)
            Instant deadline = request.getRequestedAt().atZone(clock.getZone()).toInstant()
                    .plus(properties.deadline());
            process(request, deadline);
        } catch (RuntimeException e) {
            log.error("추천 작업 실패: requestId={}", requestId, e);
            requestRepository.finish(requestId, RecommendationStatus.FAILED, FailureReason.INTERNAL);
        }
    }

    private void process(RecommendationRequest request, Instant deadline) {
        Long id = request.getId();
        resultStore.saveProgress(id, RecommendationStep.CANDIDATES, 0, 0);
        List<Long> districtIds = regionRepository.findAllByRequestIdOrderByIdAsc(id).stream()
                .map(RecommendationRequestRegion::getRegionId).toList();
        List<Long> requiredIds = requiredPlaceRepository.findAllByRequestIdOrderBySortOrderAsc(id).stream()
                .map(RecommendationRequiredPlace::getContentId).toList();
        EffectivePreference preference = preferenceService.getEffective(request.getUserId());

        List<Candidate> candidates = candidateService.rank(new CandidateQuery(request.getUserId(),
                request.getSidoRegionId(), districtIds, request.getStartDate(), request.getEndDate(),
                request.getCompanion(), request.isIndoorPreferred(), preference.styles(), preference.pet(), requiredIds,
                penalized(request)));
        resultStore.saveProgress(id, RecommendationStep.CANDIDATES, candidates.size(), 0);
        if (candidates.size() < MIN_CANDIDATES_PER_DAY * request.days()) {
            requestRepository.finish(id, RecommendationStatus.FAILED, FailureReason.NOT_ENOUGH_CANDIDATES);
            return;
        }

        int[] perDay = placesPerDay(preference.pace(), request.getCompanion());
        // 검증기와 기본 코스가 모두 하루 최대값까지만 넣으므로, 넘어도 된다고 했으면 꼭 포함할 장소가 다 들어가게 올린다
        int maxPerDay = request.isAllowOverPace()
                ? Math.max(perDay[1], Math.ceilDiv(requiredIds.size(), request.days())) : perDay[1];
        CourseContext context = new CourseContext(
                candidates.stream().collect(Collectors.toMap(Candidate::id, c -> c, (a, b) -> a, LinkedHashMap::new)),
                requiredIds, request.getStartDate(), request.days(), perDay[0], maxPerDay,
                request.getCompanion() == Companion.KIDS, request.getStartTime(), preference.timeOfDay().startTime(),
                request.getOriginName(), new LatLng(request.getOriginLat().doubleValue(), request.getOriginLng().doubleValue()),
                COURSES);
        AiCourseRequest aiRequest = aiRequest(request, preference, candidates, context);

        resultStore.saveProgress(id, RecommendationStep.COMPOSE, candidates.size(), 0);
        AiCourseResponse response = compose(aiRequest, deadline);
        resultStore.saveProgress(id, RecommendationStep.HOURS, candidates.size(), 0);
        if (response != null) {
            List<String> violations = courseValidator.validate(response, context);
            if (!violations.isEmpty()) {
                log.info("AI 코스 규칙 위반 {}건, 다시 요청: requestId={}", violations.size(), id);
                response = compose(aiRequest.withViolations(violations), deadline);
                if (response != null && !courseValidator.validate(response, context).isEmpty()) {
                    response = null;
                }
            }
        }
        boolean fallback = response == null;
        if (fallback) {
            response = fallbackCourseBuilder.build(aiRequest);
        }
        List<PlannedCourse> plans = courseValidator.toPlans(response, context);
        int selected = (int) plans.stream().flatMap(p -> p.days().stream()).flatMap(d -> d.places().stream())
                .map(p -> p.candidate().id()).distinct().count();

        resultStore.saveProgress(id, RecommendationStep.ROUTES, candidates.size(), selected);
        boolean allowExternal = clock.instant().isBefore(deadline);
        List<CourseResponse> courses = courseAssembler.assemble(plans, context, request.getCompanion().code(),
                allowExternal);
        resultStore.saveProgress(id, RecommendationStep.MEALS, candidates.size(), selected);

        RecommendationResult result = new RecommendationResult(courses,
                request.isIndoorPreferred() && indoorShortage(plans));
        try {
            resultStore.saveResult(id, result);
        } catch (DataAccessException e) {
            log.error("추천 결과 저장 실패: requestId={}", id, e);
            requestRepository.finish(id, RecommendationStatus.FAILED, FailureReason.INTERNAL);
            return;
        }
        requestRepository.finish(id, fallback ? RecommendationStatus.FALLBACK : RecommendationStatus.DONE, null);
    }

    // 마감까지 남은 시간을 AI 응답 대기 시간으로 쓴다. 너무 적게 남았으면 부르지 않고 기본 코스로 넘긴다
    private AiCourseResponse compose(AiCourseRequest aiRequest, Instant deadline) {
        Duration left = Duration.between(clock.instant(), deadline);
        if (left.compareTo(MIN_AI_TIME) < 0) {
            log.info("마감까지 {}ms 남아 AI를 부르지 않음 (기본 코스로 대신함): requestId={}", left.toMillis(),
                    aiRequest.requestId());
            return null;
        }
        try {
            return aiCourseClient.compose(aiRequest, left);
        } catch (AiCourseException e) {
            log.warn("AI 코스 생성 실패 (기본 코스로 대신함): {}", e.getMessage());
            return null;
        }
    }

    private Set<Long> penalized(RecommendationRequest request) {
        Set<Long> ids = new HashSet<>(request.excludedIds());
        if (request.getPreviousRequestId() != null) {
            resultStore.findResultQuietly(request.getPreviousRequestId())
                    .ifPresent(previous -> ids.addAll(previous.contentIds()));
        }
        return ids;
    }

    static int[] placesPerDay(Pace pace, Companion companion) {
        int min = pace == Pace.PACKED ? 4 : 2;
        int max = pace == Pace.PACKED ? 5 : 3;
        if (companion == Companion.KIDS) {
            min = Math.max(1, min - 1);
            max = max - 1;
        }
        return new int[]{min, max};
    }

    private static boolean indoorShortage(List<PlannedCourse> plans) {
        List<ContentSnapshot> places = plans.stream().flatMap(p -> p.days().stream())
                .flatMap(d -> d.places().stream()).map(p -> p.candidate().content()).toList();
        long indoor = places.stream().filter(c -> c.ioType() == IoType.INDOOR).count();
        return indoor * 2 < places.size();
    }

    private AiCourseRequest aiRequest(RecommendationRequest request, EffectivePreference preference,
                                      List<Candidate> candidates, CourseContext context) {
        ProfileView profile = preferenceProfileService.getProfile(request.getUserId(), request.getCompanion().code());
        List<AiCourseRequest.TopCategory> top = (profile.lcls2Scores() == null ? Map.<String, Double>of()
                : profile.lcls2Scores()).entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue() > 0)
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(TOP_PROFILE_CATEGORIES)
                .map(e -> new AiCourseRequest.TopCategory(e.getKey(), e.getValue()))
                .toList();
        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
        AiCourseRequest.Conditions conditions = new AiCourseRequest.Conditions(request.getStartDate(),
                request.getEndDate(), request.getStartTime(), request.getCompanion().code(),
                request.getChildAgeGroup() == null ? null : request.getChildAgeGroup().name(),
                preference.pace().code(), request.isIndoorPreferred(), preference.timeOfDay().code(),
                new AiCourseRequest.Point(context.origin().lat(), context.origin().lng()));
        AiCourseRequest.Rules rules = new AiCourseRequest.Rules(COURSES,
                new AiCourseRequest.PlacesPerDay(context.minPerDay(), context.maxPerDay()),
                MealType.LUNCH.windowStart().format(hhmm) + "-" + MealType.LUNCH.windowEnd().format(hhmm),
                MealType.DINNER.windowStart().format(hhmm) + "-" + MealType.DINNER.windowEnd().format(hhmm),
                context.kids() ? "20:00" : null);
        return new AiCourseRequest(request.getId(), conditions, new AiCourseRequest.Profile(top),
                candidates.stream().map(RecommendationWorker::toAiCandidate).toList(), rules, List.of());
    }

    private static AiCourseRequest.Candidate toAiCandidate(Candidate candidate) {
        ContentSnapshot c = candidate.content();
        boolean festival = candidate.isFestival();
        return new AiCourseRequest.Candidate(c.id(), c.name(), c.lat(), c.lng(), c.categoryName(),
                c.ioType() == null ? null : c.ioType().name(),
                festival ? c.eventStartTime() : c.openTime(), festival ? c.eventEndTime() : c.closeTime(),
                c.lastEntryTime(),
                c.restDays() == null ? null : c.restDays().stream().sorted()
                        .map(d -> d.name().substring(0, 3)).toList(),
                festival ? c.eventStartDate() : null, festival ? c.eventEndDate() : null, candidate.required());
    }
}
