# 운영 이미지. jar는 밖에서 먼저 만든다: ./gradlew bootJar (build/libs/app.jar)
# CI(.github/workflows/develop.yml)가 develop push마다 만들어 GHCR에 올린다.
FROM eclipse-temurin:21-jre-noble

# 방문 메일·배치 날짜 계산이 서울 날짜 기준이다. 이미지 기본값은 UTC라 꼭 맞춘다.
ENV TZ=Asia/Seoul

RUN groupadd --system app && useradd --system --gid app --no-create-home app
WORKDIR /app
COPY build/libs/app.jar app.jar
USER app

EXPOSE 8080
# 메모리는 컨테이너 제한(compose의 mem_limit)에 맞춰 잡는다. 메모리가 바닥나면 바로 내려가서 도커가 다시 띄운다.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
