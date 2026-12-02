# ADR-080. media를 별도 Gradle 모듈로 떼면서 순환을 막는 법

- 상태: **채택**
- 날짜: 2026-10-08
- 관련: R32, [ADR-049](ADR-049-repo-layout-by-area.md)(저장소 영역 분리), [ADR-029](ADR-029-deployment-unit-vs-service-boundary.md)(배포 단위 분리), [ADR-018](ADR-018-module-internal-packages.md)(모듈 공개 API), `commerce/settings.gradle`, `media/build.gradle`

## 맥락

- 명세(42문서) 5절의 코드 위치: 저장소 최상위 새 영역 `media/`. 주문, 결제, 재고 확정은 `commerce/`를 호출
- 실제로는 R21, R22, R25, R26이 전부 `commerce/.../shorts` 안에 구현됨. 이 ADR이 그 이탈을 바로잡음
- 요구사항
  → media는 별도 Gradle 하위 프로젝트
  → commerce와 같은 jar로 배포
  → ADR-029의 기준선("배포 단위만 나누고 서비스는 안 나눈다")을 media도 따름
  → 서비스로 나눴다면 이 ADR 자체가 필요 없었음
- 방향 문제
  → commerce 애플리케이션(메인 jar, `BeCommerceApplication`)이 media를 포함하므로 `commerce → media` 의존이 생김
  → `shorts`(media로 옮길 모듈)는 R25에서 상품 이름과 가격을 읽으려고 `order.ProductCatalogFacts`(commerce 소유)를 직접 호출
  → 그대로 옮기면 `media → commerce`도 생겨 Gradle이 설정 단계에서 바로 거부하는 순환 의존이 됨

## 선택지

- 세 번째 Gradle 모듈(예: `shared-kernel/`)을 새로 만들어 공유 유틸을 둠
  → 의존 그래프는 더 교과서적(`shared-kernel ← media`, `shared-kernel ← commerce`, `media ← commerce`)
  → media가 실제로 필요로 하는 것은 자기 자신도 안 쓰는 작은 순수 파일 2개뿐
  → 새 모듈, 새 `build.gradle`, 새 디렉터리 비용이 과함
- 두 파일을 물리적으로 옮기고 패키지 이름을 유지 (채택)
  → 지금 필요한 만큼만 바꿈
  → media가 commerce의 다른 것(Money, crypto)도 필요해지면 그때 다시 봄

## 결정

의존을 역전하고, 공유 유틸 두 개는 물리적으로 옮김

- media가 필요한 것을 스스로 인터페이스(포트)로 선언하고, 구현(어댑터)은 commerce 쪽에 둠
- `shorts` 기존 코드가 쓰던 `shared.DomainException`(예외 계층)과 `shared.Ulid`(객체 키 생성)도 commerce의 `shared` 패키지에 있어 같은 순환이 상품 조회 말고 두 번째 자리에서도 남

| 무엇 | 문제 | 해결 |
|---|---|---|
| 상품 조회(R25) | `shorts`(media)가 `order.ProductCatalogFacts`(commerce)를 직접 호출 | 포트/어댑터. media가 `ProductLookup` 인터페이스를 선언하고, 구현 `ShortsProductLookupAdapter`는 commerce 쪽에 두어 `ProductCatalogFacts`를 감쌈 |
| 예외 계층 | `ShortsException extends DomainException`(commerce 소유) | 물리적 이전. `DomainException`과 `Ulid`를 media로 옮김. 패키지 이름 `com.beomsu.becommerce.shared`는 유지하므로 commerce의 18개 파일의 `import ... DomainException`이 한 글자도 안 바뀜 |

결과
- media는 어떤 commerce 클래스도 import하지 않음
- commerce는 media에 의존하고(포함하려고), media가 정의한 포트의 구현(어댑터)을 가짐
- `DomainException`, `Ulid`를 쓰는 나머지 모듈은 이전 사실을 몰라도 됨(코드 변경 없음)

### split package

- 어댑터 `ShortsProductLookupAdapter`
  → commerce Gradle 모듈의 소스 트리에 있음
  → 패키지는 media와 같은 `com.beomsu.becommerce.shorts`
- `DomainException`, `Ulid`
  → media 모듈의 소스 트리에 있음
  → 패키지는 commerce의 나머지 `shared`(crypto, outbox, Money)와 같은 `com.beomsu.becommerce.shared`
- 같은 패키지가 두 Gradle 모듈에 걸침
- 이 저장소는 Java 모듈 시스템(JPMS, `module-info.java`)을 쓰지 않으므로 합법
- commerce가 media에 의존하는 한 classpath에서 둘 다 보임

### 모듈 경계 검증(Spring Modulith)

- `ApplicationModules`와 `ModularityTests`는 패키지 단위로 봄(Gradle 프로젝트 단위로 보지 않음)
- `shorts`, `shared` 둘 다 패키지 이름이 그대로라 합쳐진 classpath에서 이전과 같은 모듈로 보임
- `shorts`의 `package-info.java`(media 쪽)는 여전히 `allowedDependencies = { "shared", "order" }`
  → 어댑터가 물리적으로 commerce에 있어도 패키지 기준으로는 "shorts가 order를 쓴다"이므로 같은 선언이 맞음
- `ModularityTests`를 실제로 돌려 확인(검증 절 참고)

### 테스트 위치

| 테스트 | 위치 | 이유 |
|---|---|---|
| `ShortVideoTest`, `ShortVideoProductLinkingTest`, `ShortsFeedPageTest`, `UploadMetaTest` | media | 순수 단위 테스트(Spring 컨텍스트 없음). commerce를 모름 |
| `ShortsApiIntegrationTest` | commerce(옮기지 않음) | `@SpringBootTest`로 `BeCommerceApplication`(commerce 소유)을 통째로 띄우고 `SharedContainers`(commerce의 Testcontainers 헬퍼)를 씀 |
| | | media가 쓰려면 media에서 commerce로 가는 테스트 의존이 생겨 순환 위험 |
| | | 테스트 구성이어도 Gradle이 두 프로젝트의 설정을 서로 참조하게 됨 |
| | | 조립된 애플리케이션 전체를 검증하는 테스트는 그 애플리케이션을 소유한 쪽(commerce)에 둠. media는 자기 도메인 로직만 책임짐 |

### Dockerfile과 CI

- 운영 `Dockerfile`은 변경 없음
  → 빌드 단계가 이미 `COPY . .`(저장소 전체, `media/` 포함) 후 `./gradlew -p commerce bootJar`를 실행
  → `commerce/settings.gradle`에 media를 하위 프로젝트로 선언하면 Gradle이 media를 먼저 빌드해 `BOOT-INF/lib/media-*.jar`로 최종 jar에 넣음
  → 직접 확인: jar 안에 `media-0.0.1-SNAPSHOT.jar`가 있음
  → `rootProject.name`을 안 바꿔서 최종 산출물 이름도 ADR-049의 제약대로 `be-commerce-0.0.1-SNAPSHOT.jar`
  → `.dockerignore`도 `media/`를 빼지 않음(빌드 산출물 디렉터리만 뺌)
- CI(`ci.yml`)는 테스트 결과 경로만 추가
  → `./gradlew -p commerce clean test`는 Gradle의 기본 동작으로 동명 태스크를 하위 프로젝트까지 묶어 실행하므로 `:media:test`도 함께 돔(확인함)
  → 결과 XML이 `media/build/test-results/test/`에 따로 남아, "건너뛴 테스트 검사"와 "리포트 업로드" 두 스텝을 media 경로용으로 하나씩 추가

## 검증

- `./gradlew -p commerce projects`: `:media`가 하위 프로젝트로 보임
- `./gradlew -p commerce test`: BUILD SUCCESSFUL
  → commerce 1,373건 + media 35건 = 1,408건, 실패 0
  → 이전 합계와 같음(옮기면서 잃은 테스트 없음)
- `ModularityTests`(모듈 경계 검증) 통과
- `./gradlew --no-daemon -p commerce bootJar -x test`: 성공
  → `be-commerce-0.0.1-SNAPSHOT.jar` 안에 `media-0.0.1-SNAPSHOT.jar`가 `BOOT-INF/lib/`로 들어 있음을 직접 열어 확인
- 재기동 후 `GET /api/v1/shorts/feed`(공개) 200, `GET /api/v1/shorts/1`(판매자 전용) 401
  → 이전과 동일. 동작을 바꾸지 않는 이전이라는 확인

## 대가

- 세 번째 Gradle 모듈(`shared-kernel`)을 만들지 않음
  → 지금은 옮길 것이 2개 파일뿐이라 과한 구조
  → media가 commerce의 다른 공유 타입을 더 필요로 하면 이 결정을 다시 봄
- 포트와 어댑터 원칙(media가 선언, commerce가 구현)을 Money나 crypto 같은 다른 공유 타입에는 아직 넓히지 않음
  → 지금 media가 그것들을 쓰지 않기 때문
- split package가 README만 읽는 사람에게는 안 보임
  → `com.beomsu.becommerce.shorts` 패키지의 파일 하나(`ShortsProductLookupAdapter`)가 다른 Gradle 모듈에 있다는 사실은 이 ADR과 그 파일의 자바독에만 적혀 있음
  → grep으로 패키지 전체를 찾으면 두 디렉터리에서 나옴
- media의 `integrationTest`(Spring Modulith 변경 기반 선택)는 다시 보지 않음
  → `tools/ci_modulith_scope.py`가 media 쪽 변경을 어떻게 범위로 잡는지는 확인하지 않음
  → 이 저장소의 `integrationTest`는 이번 변경이 건드리지 않는 commerce 전용 태스크이기 때문
