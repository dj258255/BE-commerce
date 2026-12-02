# ADR-075. 캐시 채우기와 무효화의 경합: lease 없음 대 lease 대 버전 비교

- 상태: 채택(비교 실험, 프로덕션 미배선)
- 날짜: 2026-09-28
- 관련: [ADR-070](ADR-070-cache-expiry-stampede-single-flight.md)(같은 파일의 만료 몰림 실험), `FacetCache`(ADR-044), 이슈 #428, `CacheStampedeExperimentTest#versionCheckPreventsStaleSetButNotSameVersionBug`

## 맥락

- Memcache lease 원 논문(NSDI 2013)은 "two problems: stale sets and thundering herds"를 함께 푼다.
- `CacheStampedeExperimentTest`(#418, ADR-070)는 그중 thundering herd(만료 순간 동시 로드 몰림)만 다룸
- 이 실험은 나머지 하나인 stale set을 다룸
  - 캐시 무효화가 먼저 오고, 그 전에 시작된 느린 캐시 채우기(로더)가 나중에 끝나 옛 값을 write-back
  - 그 값이 다음 만료까지 캐시에 남음
- Meta "Cache made consistent"(같은 블로그, 직접 확인)가 밝힌 실제 사고
  - 캐시에 "metadata=0 @version 4", DB에 "metadata=1 @version 4"가 무한히 남음
  - 원인: 오류 처리의 "버전이 지정값보다 작으면 캐시 항목을 지운다"가 같은 버전의 틀린 항목을 잡지 못함
- 이 실험은 그 실패 모드까지 재현

## 측정 방법

- `CacheStampedeExperimentTest`(`@Tag("experiment")`, 순수 JUnit, Docker 불필요)에 새 테스트를 추가
- `FacetCache`에는 배선하지 않음
- 로더 하나(무효화 이전 버전을 읽고 100ms 뒤 write-back)와 무효화 하나(DB와 캐시를 함께 새 값으로 씀)를 동시에 실행
- 무효화 시각을 0~200ms(로더 지연의 2배)에서 10ms 간격으로 스캔해 21개 트라이얼
- 무효화가 로드 완료(100ms) 전에 시작된 트라이얼(10개)만 경합으로 계수
  - 그중 최종 캐시가 DB와 다른 비율이 불일치율
- 조건 넷
  - NO_LEASE: write-back이 버전 확인 없이 무조건 덮어씀
  - LEASE: 동시 로드 중복 제거(single-flight)만 있고 write-back에 버전 확인 없음
    - 로더가 하나뿐이라 중복 제거가 개입할 일이 없어 코드 경로가 NO_LEASE와 같음(의도된 관찰)
    - 다른 로더가 있어도 write-back 시점 문제는 그대로
  - VERSION_CHECK: 읽은 버전이 현재 캐시 버전보다 낮으면 write-back 거부
    - 정상 무효화(버전이 오름)를 가정
  - VERSION_CHECK_SAME_VERSION_BUG: 같은 버전 검사를 쓰되 무효화가 버전을 올리지 않고 값만 바꿈(Meta 사고 재현)
- 판정 기준은 측정 전 [이슈 #428](https://github.com/dj258255/BE-commerce/issues/428)에 기록

## 실측 결과

| 조건 | 경합 트라이얼 | 불일치 건수 | 불일치율 |
|---|---:|---:|---:|
| NO_LEASE | 10/21 | 10 | 1.00 |
| LEASE | 10/21 | 10 | 1.00 |
| VERSION_CHECK | 10/21 | 0 | 0.00 |
| VERSION_CHECK_SAME_VERSION_BUG | 10/21 | 10 | 1.00 |

## 가설 판정

측정 전 이슈 #428에 적은 네 가지가 모두 맞았다.

1. NO_LEASE의 불일치율은 1.00(경합 트라이얼 전부)
2. LEASE의 불일치율(1.00)이 NO_LEASE(1.00)와 완전히 같음
   - lease가 막는 것은 중복 로드(thundering herd)이고 무효화와 채우기의 순서 경합(stale set)은 막지 못함
   - 코드 경로가 그대로 보여줌(로더가 하나뿐이라 dedup이 작동할 일이 없었음)
3. VERSION_CHECK의 불일치율은 0.00으로 NO_LEASE와 LEASE(1.00)보다 뚜렷이 낮음
   - 버전이 오르는 정상 무효화에서는 write-back의 낮은 버전이 매번 거부됨
4. 같은 버전으로 값만 바꾸는 무효화(Meta 사고 재현)에서는 VERSION_CHECK도 불일치율 1.00
   - 정상 무효화 때(0.00)보다 뚜렷이 높음
   - 버전이 낮으면 거부하는 방식은 같은 버전의 다른 값을 구분하지 못함

## 한계

- 실제 Memcache/Redis 프로토콜의 토큰과 리스 만료 세부 규칙은 재현하지 않음
  - write-back 시점의 버전 비교 하나로 근사
- ten nines 같은 가용성 수치는 재지 않음
  - 불일치율 하나만 확인
- `FacetCache`(ADR-044)에 실제로 배선하지 않음
- 어떤 무효화가 버전을 올리지 않는 원인(애플리케이션 버그)은 재현하지 않음
  - 버전을 올리지 않는 무효화가 있을 때의 결과만 모사
- Meta의 실제 수정(버전 비교 로직을 값 비교로 보강하거나 같은 버전의 다른 값을 별도로 감지하는 방법)은 설계와 측정을 하지 않음
  - 실패 모드를 재현하는 데서 멈춤
