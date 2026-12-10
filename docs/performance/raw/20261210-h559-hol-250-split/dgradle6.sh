#!/bin/bash
# 컨테이너(같은 colima k6 VM) 안에서 pay-k6h Gradle 실행. 테스트 JVM 과 MySQL · 브로커가 같은 VM 안에서 붙는다
export DOCKER_HOST=unix://$HOME/.colima/k6/docker.sock
docker rm -f g559 >/dev/null 2>&1
exec docker run --rm --name g559 \
  -v $HOME/Desktop/pay-k6h:/w -v $HOME/.gradle/caches/modules-2:/ro/modules-2:ro -v gh559:/gh \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e GRADLE_USER_HOME=/gh -e GRADLE_RO_DEP_CACHE=/ro -e TESTCONTAINERS_RYUK_DISABLED=true \
  -w /w eclipse-temurin:21-jdk ./gradlew --no-daemon "$@"
