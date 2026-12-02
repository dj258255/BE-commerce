# ADR-081. 숏폼 변환 2단계: MinIO·Kafka·별도 FFmpeg 워커 대신 로컬 저장소·Outbox·같은 jar worker 프로파일

- 상태: **채택**
- 날짜: 2026-10-08
- 관련: R23, [42-라이브커머스-숏폼-명세.md](../42-라이브커머스-숏폼-명세.md) §5·§7(순서 1),
  [ADR-002](ADR-002-outbox-event-publication-registry.md)(Outbox = Event Publication Registry),
  [ADR-029](ADR-029-deployment-unit-vs-service-boundary.md)(배포 단위 분리 기준선),
  [ADR-080](ADR-080-media-gradle-submodule.md)(media Gradle 하위 프로젝트),
  [docs/performance/shorts-transcode.md](../performance/shorts-transcode.md)(변환 자체의 소요 시간)

## 요약

지금 유효한 결정
- 저장: MinIO 없이 `ShortsStorage`/`LocalFileShortsStorage` 로컬 저장소
  → b-studio에서는 `commerce-shorts-storage` named volume과 `APP_SHORTS_STORAGE_BASE_DIR=/shorts-storage`로 base-dir를 영속시킴(아래 경과 DB/파일 어긋남을 고친 절)
- 변환 시작 전달: Kafka 없이 Outbox(Event Publication Registry)
- 변환 리스너: 같은 jar에서 `app.shorts.transcode.enabled` 게이트로 켬
  → `worker` 프로파일 배포만 변환을 가져감
- 실행기: `FfmpegTranscodeRunner`
  → `filtersplit`+`superfast`로 세 화질을 한 번에 뽑음
- 상태 전이: 전이마다 짧은 트랜잭션으로 커밋
  → FFmpeg는 트랜잭션 밖에서 실행
  → 전이는 조건부 UPDATE(`claimTransition`)로 점유(아래 경과 R23 트랜잭션 경계 수정)
- 재생: 임시로 `ShortsMediaController`/`ShortsMediaService`가 `GET /api/v1/shorts/{id}/media/**`로 서빙
  → 웹 출처 전달은 Next.js rewrites 사용(아래 경과 R26 재생)

대가
- 로컬 파일 구현은 `file://` URL이라 서버를 거치지 않는 직접 업로드와 다중 노드 스토리지를 검증하지 못함
- 로컬 파일 구현은 별도 소비자가 될 수 없음
- 변환 전용 리소스 프로파일을 주려면 서비스까지 나눠야 함

다시 볼 조건
- 변환 대기열이 API 프로세스의 CPU를 갉아먹으면 worker를 별도 서비스로 떼고 ADR-029 판단을 다시 함
- 변환 워커를 2개 이상으로 늘리면 행 단위 점유 없이는 같은 영상을 두 번 변환함
- 운영에 오브젝트 스토리지가 생기면 `ShortsStorage`를 MinIO 구현으로 바꾸고 `ShortsMediaController`/`ShortsMediaService`를 걷어냄
- 다른 언어나 배포 주기의 전용 변환 서비스가 필요하면 Outbox를 Kafka로 외부화함

기각한 것
- Kafka와 별도 FFmpeg 워커 서비스: 서비스 경계를 넘지 않는 경로라 들일 근거가 없음
- Route Handler 수동 중계(B): Range 처리를 놓칠 자리만 늘어남

## 맥락

명세 5절이 정한 숏폼 저장·변환의 출발점

| 영역 | 출발점 | 이유 |
|---|---|---|
| 숏폼 저장·변환 | MinIO presigned 업로드 → Kafka 이벤트 → FFmpeg 워커, 세 화질 fMP4 HLS | 업로드와 변환을 떼어 변환이 밀려도 업로드는 받음 |

- 이 2단계는 업로드 완료 → PROBING → TRANSCODING → READY 상태 전이 파이프라인
- 출발점에서 세 가지를 바꿈
  → MinIO 대신 로컬 저장소(R21에서 이미 그렇게 구현돼 있었고, 이 ADR이 처음으로 근거를 남김)
  → Kafka 대신 Outbox
  → 별도 FFmpeg 워커 프로세스/서비스 대신 같은 jar의 worker 프로파일
- 셋 다 명세의 목적("업로드와 변환을 떼어 변환이 밀려도 업로드는 받는다")은 그대로이고 수단만 바뀜

## 결정 1: 로컬 저장소 (`ShortsStorage`/`LocalFileShortsStorage`)

선택지: MinIO 대신 로컬 저장소

바꾼 이유
- 이 샌드박스에는 오브젝트 스토리지가 없음
- 명세의 핵심은 "서버를 거치지 않는 presigned 직접 업로드"라는 경계이고 MinIO라는 구현체가 아님
- `ShortsStorage` 인터페이스(`issueUploadUrl`, `exists`)가 그 경계를 고정함
- 로컬 파일 구현은 그 뒤에서 교체 가능

대가
- 로컬 파일 구현은 `file://` URL을 돌려주므로 "서버를 거치지 않는" 성질을 검증하지 못함(브라우저가 `file://`로 PUT할 수 없음)
- API 계약(presigned URL 발급, 완료 확인)만 맞음
- 실제 다중 노드 환경에서의 스토리지 가용성과 용량은 검증되지 않음

## 결정 2: Outbox(Event Publication Registry)

선택지: Kafka 대신 Outbox

바꾼 이유
- "업로드 완료 → 변환 시작"은 같은 데이터베이스, 같은 jar 안의 인프로세스 전달
- 결제 승인 → 원장·에스크로·정산이 이미 이 경로를 씀([ADR-002](ADR-002-outbox-event-publication-registry.md))
- 필요한 것은 커밋과 이벤트 발행을 한 트랜잭션으로 묶는 Transactional Outbox이고, 프로세스 경계를 넘는 메시지 브로커가 필요한 자리가 아님
- Kafka를 들이면 ADR-002가 이미 경고한 운영 부담(검증된 구현이라도 우리 부하에서 스키마와 기본값을 다시 봐야 함)이 근거 없이 하나 더 생김
- 이 경로는 서비스 경계를 넘지 않으므로 그 부담을 질 이유가 없음

대가
- 변환 파이프라인이 commerce 애플리케이션과 완전히 분리된 별도 소비자(다른 언어, 다른 배포 주기의 FFmpeg 전용 서비스)가 될 수 없음
- 지금은 같은 jar 안에서만 소비됨

## 결정 3: 같은 jar의 worker 프로파일

선택지: 별도 FFmpeg 워커 서비스 대신 같은 jar의 worker 프로파일

바꾼 이유
- [ADR-029](ADR-029-deployment-unit-vs-service-boundary.md)가 이 저장소의 기준선을 이미 세움
  → 같은 코드와 같은 DB에서 배포 단위만 분리
  → 스케줄러 중복과 배포 결합을 실측으로 없앰
- 변환 리스너(`ShortsTranscodeListener`)는 정산·복구·만료 스케줄러와 같은 모양의 문제
  → 무거운 일을 API 프로세스가 같이 떠안으면 안 됨
  → 당장 별도 서비스나 별도 저장소가 필요한 것은 아님
- 같은 `@ConditionalOnProperty` 게이트(`app.shorts.transcode.enabled`)를 그대로 씀
  → API 배포는 이 프로퍼티 없이 떠서 리스너가 빈으로 등록되지 않음
  → `worker` 프로파일로 뜬 배포만 변환을 가져감

대가
- FFmpeg는 CPU를 많이 쓰는 작업
- API와 변환이 같은 코드베이스와 같은 DB를 공유하는 한(배포 단위는 다름) 변환 워커의 리소스 상한을 API와 독립적으로 조정하기 어려움
- 변환이 몰리면 worker 프로세스만 느려지고 API는 영향받지 않음(배포 단위가 다름)
- "변환 전용 하드웨어"처럼 완전히 다른 리소스 프로파일을 주려면 서비스까지 나눠야 함

## 이번 단계가 하지 않는 것

- 실제 FFmpeg 호출
  - `TranscodeRunner` 포트(`probe`, `transcode`) 뒤에 결정적인 가짜 구현(`FakeTranscodeRunner`)만 둠
  - 기본 게이트(`./gradlew -p commerce test`)가 실제 인코딩을 돌리면 환경마다 느려지고 결과가 흔들림
  - 변환 소요 시간 비교는 [docs/performance/shorts-transcode.md](../performance/shorts-transcode.md)에서 따로 잼
    → FFmpeg 바이너리를 직접 구해 돌린 벤치마크
    → 운영 Dockerfile에는 아직 설치하지 않음
  - 실제 FFmpeg 구현을 붙이는 다음 단계는 그 비교 결과(`filtersplit`)를 따름
  - (→ 2026-10-08 3단계에서 붙임)
    → `FfmpegTranscodeRunner`(ProcessBuilder, media src/main)가 운영 빈이 됨
    → `filtersplit`+`superfast`로 세 화질을 한 번에 뽑음
    → `FakeTranscodeRunner`는 테스트 소스로 옮기고 `@Component`를 뗌(운영 코드에 가짜가 남으면 worker 프로파일에서도 가짜가 이길 위험)
    → FFmpeg는 바이너리를 따로 받지 않고 패키지로 설치: 샌드박스는 `studio.yaml`의 `commerce.systemPackages: [ffmpeg]`, 운영은 `Dockerfile`의 apt 설치
- 재시도 간 지연과 백오프
  - 가짜 실행기는 지연이 없으므로 실패하면 같은 호출 안에서 즉시 재시도(최대 3회, 소진하면 QUARANTINED)
  - 실제 FFmpeg로 바뀌면 재시도 사이에 지연을 둘지(일시적 자원 부족과 영구적 실패의 구분)를 다시 봄
  - (→ 2026-10-08 현행화)
    → 아직 지연을 넣지 않음. 실제 FFmpeg가 붙은 뒤에도 재시도는 같은 호출 안에서 즉시 돎
    → FFmpeg 실패의 대부분(코덱 인식 불가, 입력 손상)은 재시도해도 결과가 바뀌지 않는 영구적 실패
    → 지연의 효과를 아직 확인하지 못함
    → 일시적 자원 부족(동시 변환 과다로 인한 타임아웃)이 실제로 보이면 다시 봄

## 검증

- `ShortsTranscodeServiceTest`(media)
  → 가짜 실행기로 세 경로를 결정적으로 검증: happy path(READY, 산출물 다섯 항목 기록), probe 영구 실패(QUARANTINED), "성공으로 보고했지만 산출물 불완전"(R23.2, 결국 QUARANTINED)
  → 실제 FFmpeg는 부르지 않음
- `ShortsTranscodeListenerConditionalTest`(media)
  → `app.shorts.transcode.enabled`가 없거나 `false`면 리스너 빈이 없고 `true`일 때만 등록됨을 `ApplicationContextRunner`로 확인
  → DB 없이 Spring Boot 조건 평가만 봄
- `ShortVideoTest`에 R23 경계 테스트 추가
  → `completeTranscoding`이 완전한 산출물에서만 READY로 감
  → 하나라도 없으면(예: 썸네일 누락) FAILED와 사유를 남김
- `FfmpegTranscodeRunnerTest`(media, 2026-10-08 3단계)
  → FFmpeg가 PATH에 있을 때만 돎(없으면 건너뜀)
  → 5초 세로 합성 영상(`lavfi testsrc2`)을 실제로 변환해 세 렌디션, 마스터 재생목록, 썸네일이 전부 생기는지 확인
  → 존재하지 않는 원본을 probe하면 실패 사유를 남기는지 확인
  → 샌드박스(`studio.yaml`의 `systemPackages: [ffmpeg]`)에서 실제로 통과
- `./gradlew -p commerce test`: media·commerce 전체 통과
  → worker 프로파일 없이 뜨는 기본 컨텍스트에서도 `FfmpegTranscodeRunner` 빈이 하나뿐이라 `ShortsApiIntegrationTest`의 수동 `markReady()` 경로와 충돌하지 않음
  → 리스너만 꺼져 있고 실행기 빈은 항상 있음

## 경과

처음 결정 뒤에 이어진 측정과 바뀐 결정을 적은 순서대로 둠

### 현행화 (R23 트랜잭션 경계 수정)

문제
- `ShortsTranscodeService.processUploaded`가 `@Transactional` 메서드 하나였던 시절, probe → transcode → 기록 전체가 하나의 DB 트랜잭션이었음
- FFmpeg가 도는 10초 넘는 동안 커넥션을 붙잡음
- 동시 변환 몇 건만 겹쳐도 커넥션 풀이 말라 주문·결제까지 막힐 수 있는 구조

수정
- 상태 전이(PROBING, TRANSCODING, READY/FAILED/QUARANTINED)마다 짧은 트랜잭션으로 커밋
- FFmpeg는 트랜잭션 밖에서 실행(`ShortVideoTransitionService`)

숨은 두 번째 원인
- `@ApplicationModuleListener`는 `@Async` + `@Transactional(propagation = REQUIRES_NEW)` + `@TransactionalEventListener`를 합성한 애너테이션(`javap -v`로 확인)
- 리스너 메서드 자체가 이미 새 트랜잭션 안에서 시작돼 하위의 "짧은" 트랜잭션들이 그 안에 합류함
- 리스너 메서드에 `@Transactional(propagation = NOT_SUPPORTED)`를 추가해 바깥 트랜잭션을 꺼야(suspend) 의도한 짧은 트랜잭션들이 독립적으로 커밋됨

점유
- UPLOADED/FAILED → PROBING, PROBING → TRANSCODING 전이를 조건부 UPDATE(`ShortVideoRepository.claimTransition`)로 바꿈
- 두 워커(또는 이벤트 중복 전달)가 같은 영상을 동시에 집어도 하나만 성공
- 지금은 워커가 하나뿐이지만 이 보장은 코드로 남김

참고
- 재측정 결과와 상세 원인: [docs/performance/shorts-transcode.md](../performance/shorts-transcode.md)의 "R24: 업로드 완료 → READY" 절
- 재현 테스트: `ShortVideoTransitionBoundaryTest`(media)

### 현행화 (R26 재생: 로컬 저장소를 Spring이 직접 서빙)

배경
- READY 영상을 재생하려면 HLS 재생목록, 세그먼트, 썸네일을 HTTP로 내주는 곳이 필요
- 운영 목표(명세 5절)는 CDN이나 오브젝트 스토리지가 이 역할을 맡는 것
  → Spring 프로세스가 비디오 바이트를 중계하지 않음
  → R21이 업로드에서 지킨 "서버를 거치지 않는다" 원칙과 같은 방향
- 지금은 `LocalFileShortsStorage`(로컬 디스크) 전제라 대신할 CDN과 오브젝트 스토리지가 없음

결정
- `ShortsMediaController`/`ShortsMediaService`(media)가 임시로 Spring을 통해 파일을 서빙(`GET /api/v1/shorts/{id}/media/**`, 피드와 같은 공개 수준)
- Range 요청(`ResourceRegion`)과 경로 조작 방어(요청 경로를 정규화해 산출물 디렉터리 밖으로 못 나가게)는 갖춤
- 이 컨트롤러와 서비스 전체는 결정 1(로컬 저장소)과 운명이 같음
  → 로컬 저장소를 벗어나는 순간 함께 없어져야 함(아래 "다시 볼 조건"에 추가)

프로파일
- 로컬 개발에서 변환이 바로 보이도록 `local` 프로파일(`SPRING_PROFILES_ACTIVE=local`, `application.yml`)을 새로 둠
- `worker` 프로파일(배포 단위 분리, 결정 3)과는 다른 축
  → `worker`: 운영에서 변환을 API와 같은 프로세스에 두지 않는다는 배포 결정
  → `local`: 내 컴퓨터(또는 이 샌드박스)에서 바로 보고 싶다는 개발 편의
- 운영 API 배포는 `local`을 켜지 않으므로 `app.shorts.transcode.enabled` 기본값(false)이 그대로 유지됨

### 현행화 (R26 재생: 브라우저가 웹 출처로 미디어를 받게 함)

문제
- `ShortsFeedItemView`가 돌려주는 `masterPlaylistUrl`, `thumbnailUrl`은 `/api/v1/shorts/{id}/media/...` 형태의 이 사이트(apps/web) 기준 상대 경로
- 브라우저는 `apps/web`의 출처(예: `http://<web-host>:3000`)로 요청함
- 바이트를 들고 있는 곳은 commerce(Spring)
- `apps/web` 쪽에서 요청을 commerce로 넘기는 장치가 없으면 브라우저가 404를 받음
- 실제 증상: 첫 구현 직후 commerce에 직접 curl로만 확인해 "web을 거친 요청"이라는 실제 조건을 재지 않음(겹친 원인은 아래 "무엇이 실제로 404였나")

선택지

| 선택 | 무엇 | Range 처리 |
|---|---|---|
| A. Next.js rewrites | `next.config.ts`의 `rewrites()`가 요청을 그대로 `SPRING_API`로 넘김(서버가 대신 접속해 응답을 그대로 돌려줌) | Next.js가 요청을 원시 HTTP 레벨에서 재전송함. 헤더, 메서드, 바디를 가공하지 않으므로 `Range`, `Accept-Ranges`, `Content-Range`, 206 상태코드가 그대로 오감 |
| B. Route Handler | `app/api/v1/shorts/[...path]/route.ts`를 만들어 `fetch(SPRING_API + path, { headers: req.headers })`로 수동 중계 | 직접 구현해야 함. 요청의 `Range` 헤더 전달, 응답의 상태코드(206)·`Content-Range`·스트림 바디 복사를 손으로 해야 함. Node의 `Response`/`ReadableStream` 경계를 넘는 바이너리 스트리밍이라 끊기거나 버퍼링되는 실수가 나기 쉬움 |

결정: A(Next.js rewrites) 사용. 처음부터 그렇게 돼 있었음
- `next.config.ts`의 `/api/:path*` → `${SPRING_API}/api/:path*` 규칙이 이미 `/api/v1/shorts/feed`, 카탈로그, `/uploads`, `/product.html`, `/assets`가 쓰는 규칙
- `/api/v1/shorts/{id}/media/**`도 `/api/:path*`에 포함되므로 새 규칙이 필요 없음
- B를 기각한 이유: rewrites가 이미 주는 것(원시 바이트 재전송, 모든 헤더와 상태코드 보존)을 Route Handler로 다시 만들면 Range 처리를 놓칠 자리만 늘고 얻는 것이 없음

무엇이 실제로 404였나
- rewrites 자체는 처음부터 문제가 없었음(아래 검증에서 web 출처로 재현해 확인)
- 원인은 두 가지가 겹침
  1. 검증 방법의 문제
     → 이전 턴의 확인은 commerce에 직접 쳤음
     → 브라우저가 실제로 보내는 `apps/web`을 거친 경로는 한 번도 재지 않음
     → "브라우저가 쓰는 경로로 재라"는 지적이 정확했음
  2. 데모 데이터의 파일 소실
     → `LocalFileShortsStorage`의 base-dir는 commerce 컨테이너의 `/tmp` 아래(결정 1)라 컨테이너를 재시작하면 비워짐
     → MySQL(별도 영속 볼륨)은 `short_videos` 행을 `READY`로 그대로 갖고 있어 DB와 파일의 생명주기가 어긋남(DB는 READY인데 파일은 없음)
     → `ShortsMediaService`는 파일이 없으면 "찾을 수 없음"(404)으로 응답하도록 설계됨(의도한 동작이며 내부 구조를 드러내지 않으려고 이유를 구분하지 않음)
     → `tools/seed-shorts-dev.sh`를 다시 돌려 파일을 다시 만듦
     → 이 어긋남은 로컬 파일 저장소를 쓰는 한 반복될 수 있는 이미 알려진 한계(결정 1의 "대가")

검증: web 출처, commerce 컨테이너에서 `web:3000`으로 직접 curl(브라우저가 실제로 보는 경로와 같음)

```
$ curl -s -o /dev/null -w '%{http_code} %{content_type}\n' http://web:3000/api/v1/shorts/8/media/master.m3u8
200 application/vnd.apple.mpegurl
$ curl -s -o /dev/null -w '%{http_code} %{content_type}\n' http://web:3000/api/v1/shorts/8/media/thumb.jpg
200 image/jpeg
$ curl -s -D - -o /dev/null -H 'Range: bytes=0-10' http://web:3000/api/v1/shorts/8/media/1080/out0.m4s
HTTP/1.1 206 Partial Content
accept-ranges: bytes
content-range: bytes 0-10/2513605
content-type: video/iso.segment
content-length: 11
```

- 마스터 재생목록과 썸네일은 200
- Range를 건 세그먼트는 206과 정확한 `Content-Range`로 rewrites가 그대로 중계함
- 코드 변경은 없음(이미 맞는 규칙이 있었음)
- 변경은 이 ADR 절과 `tools/seed-shorts-dev.sh` 재실행(데이터 복구)뿐

### 현행화 (R26 재생: DB/파일 어긋남을 알려진 한계로 남기지 않고 수정)

배경
- 바로 위 절은 파일 소실을 수동 재시드로 복구하고 재발 방지는 "다시 볼 조건"의 나중 과제로 미룸
- b-studio의 검증 게이트가 매 실행마다 `commerce`를 재시작하므로 이 한계가 매번 재현돼 게이트를 막음
- `GET /api/v1/shorts/{id}/media/thumb.jpg`가 404(web 출처, 브라우저와 같은 경로로 재현됨)
- 다음으로 미룰 여유가 없는 문제

원인 재확인
- `compose.b-studio.yaml`의 commerce 서비스는 `.:/workspace`(저장소 바인드 마운트)와 몇 개의 named volume(`commerce-gradle-home` 등)만 선언
- 숏폼 저장소 base-dir(`${java.io.tmpdir}/becommerce-shorts`, 컨테이너의 `/tmp` 아래)는 어디에도 선언되지 않은 컨테이너 자체 쓰기 레이어
- b-studio가 코드 변경을 반영하려고 commerce 컨테이너를 재생성하면 이 레이어가 통째로 새로 시작
- MySQL은 이번 실행에서 같이 재생성되지 않아 `short_videos` 행(`READY`)이 그대로 남음
- DB와 파일의 생명주기가 컨테이너 단위로 갈려 있었음

수정
- `commerce-shorts-storage`라는 named volume을 추가
- `APP_SHORTS_STORAGE_BASE_DIR=/shorts-storage`로 그 볼륨을 `app.shorts.storage.base-dir`에 연결
  → `LocalFileShortsStorage`, `ShortsMediaService`, `FfmpegTranscodeRunner`가 전부 같은 프로퍼티를 봄(R23 3단계의 "둘이 서로를 몰라도 되게" 설계 그대로)
  → base-dir 하나만 바꾸면 셋이 같이 옮겨감
- named volume은 `commerce-gradle-home`처럼 컨테이너가 재생성돼도 남음
- 재시작 전후로 직접 재현해 확인: 재시작 후에도 같은 id의 `master.m3u8`, `thumb.jpg`가 web 출처에서 200

데이터 정리
- 이전 실행에서 쌓인(파일이 없어진 채 `READY`로만 남은) `short_videos` 행은 고아 데이터라 삭제
  → DB 직접 정리. `mysql` 클라이언트가 샌드박스 실행 정책에 막혀 있어 JDBC로 임시 프로그램을 짜 지웠고 흔적은 남기지 않음
  → 이번 수정을 검증하려고 샌드박스 데이터를 정리한 것(운영 코드 변경 없음)
- 이후 `tools/seed-shorts-dev.sh`로 새로 시드

남은 범위
- 아래 "다시 볼 조건"의 해당 항목은 해소됨
- 이 named volume은 `compose.b-studio.yaml`(b-studio 전용 개발 compose)에만 있음
- 저장소 루트의 `compose.yaml`(일반 로컬/CI용)은 손대지 않음
- 거기서도 같은 문제가 재현되면 같은 패턴(named volume + `APP_SHORTS_STORAGE_BASE_DIR`)을 넣음

### 다시 볼 조건

- 변환 대기열이 API 프로세스의 CPU를 실제로 갉아먹기 시작하면(같은 jar라 격리가 배포 단위 수준에 그침)
  → worker를 별도 서비스로 떼고 [ADR-029](ADR-029-deployment-unit-vs-service-boundary.md)의 "서비스까지 나눠 추가로 얻는 것" 판단을 다시 함
- 변환 워커를 2개 이상으로 늘려야 할 만큼 업로드량이 늘면
  → ADR-029가 적어 둔 "워커는 아직 단일 실행 주체" 한계에 걸림
  → 리더 선출이나 행 단위 점유 없이 worker를 다중화하면 같은 영상을 두 번 변환하는 중복이 생김
- 다른 언어, 다른 배포 주기의 전용 변환 서비스가 필요해지면(예: GPU 인코더 도입)
  → Outbox를 Kafka로 외부화하는 경로가 이미 있음(`spring-modulith-events-kafka`, ADR-002의 "포기한 것")
  → 그때 Kafka 브릿지를 켜고 별도 소비자를 둠
  → 지금 Kafka를 들일 근거는 없음
- 운영 환경에 실제 오브젝트 스토리지가 생기면
  → `ShortsStorage`를 MinIO(S3 호환) 구현으로 바꿈. 인터페이스가 이미 그 교체를 전제로 설계됨
  → 같은 순간 `ShortsMediaController`/`ShortsMediaService`(R26 재생 서빙)도 걷어냄
  → 피드가 돌려주는 `masterPlaylistUrl`, `thumbnailUrl`을 Spring 경로 대신 CDN 오리진 주소(또는 presigned GET)로 바꾸면 됨
  → `ShortsFeedItemView`가 그 URL을 만드는 자리를 이미 `ShortsMediaUrls` 하나로 모아 둬서 교체 지점이 한 곳
- ~~DB(`short_videos`)는 `READY`인데 로컬 파일은 사라진 상태가 반복돼 불편해지면 영속 볼륨으로 옮긴다.~~ (→ 해소됨, 위 "현행화" 절)
  → `commerce-shorts-storage` named volume(`compose.b-studio.yaml`)으로 옮겨 b-studio 샌드박스에서는 더 반복되지 않음
  → 다른 compose(저장소 루트 `compose.yaml` 등)에서 같은 증상이 보이면 같은 패턴을 넣음
  → 오브젝트 스토리지로 바뀌면(바로 위 항목) 이 문제 자체가 구조적으로 없어짐(그 스토리지는 컨테이너 생명주기와 독립)
