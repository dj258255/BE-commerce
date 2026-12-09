#!/bin/bash
# 컨테이너 안에서 pay-k5 Gradle 실행. macOS syspolicyd 를 거치지 않으려는 것
export DOCKER_HOST=unix://$HOME/.colima/k5/docker.sock
docker rm -f g555 >/dev/null 2>&1
exec docker run --rm --name g555 \
  -v $HOME/Desktop/pay-k5:/w -v $HOME/.gradle/caches/modules-2:/ro/modules-2:ro -v gh555:/gh \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e GRADLE_USER_HOME=/gh -e GRADLE_RO_DEP_CACHE=/ro -e TESTCONTAINERS_RYUK_DISABLED=true -e JAVA_TOOL_OPTIONS="${DG_JTO:-}" \
  -w /w eclipse-temurin:21-jdk ./gradlew --no-daemon "$@"
