# #557 원자료: share group 빈 시간의 원인과 맥 재측정

예측과 판정 기준은 측정 전에 이슈 #557에 적었고, 결과를 본 뒤 더한 칸(shareStart)의 기준은 본 측정 전 댓글로 적었다. 해석은 ADR-094, ADR-092, payout-zombie.md, settlement-kafka-hol.md에 있다.

환경: 테스트 JVM과 소비자 JVM은 맥, 브로커(apache/kafka:4.4.0)와 MySQL은 colima VM. #555의 nodelay 설정은 쓰지 않았다(맥 loopback에는 필요 없음).

## 판정에 쓴 파일

| 파일 | 내용 |
|---|---|
| `share-idle.txt` | 미리 정한 칸. share SYNC1 · IMPLICIT1 × `fetch.max.wait.ms` 500 · 50 + group P4, 소비자 4, 3회. 소비자 빈 시간과 브로커 JMX 구간 차이 |
| `share-start.txt` | 결과를 본 뒤 더한 칸. share 세 방식 × {3초만 기다림, assignment까지 기다림} + group P1 · P4, 소비자 4, 5회. 시작 지연 열 |
| `consumer-log-sync1-{fixed3s,assigned}-r2-A.txt` | 위 칸 2회차 소비자 A의 로그. 첫 heartbeat 빈 assignment와 5초 뒤 partition 수신 시각. 처음에는 `.log`로 넣어 저장소의 `*.log` 무시 규칙에 걸려 빠졌고 #559에서 `.txt`로 다시 넣었다 |
| `share-grid.txt` | #555와 같은 장치(3초만 기다림)로 맥에서 돌린 격자 5회. 환경 비교용 |
| `churn.txt` | 새 프로토콜 rebalance 연타 4회 |
| `ooo-crash-{1,2,3}.txt` | 순서 밖 커밋 끊기, 회차마다 승인 지연 5초 · 60초 |

행 끝 두 열(SI · SS · TPG · CH)은 시작 · 끝 epoch이다.

## 판정에 쓰지 않은 파일

| 파일 | 이유 |
|---|---|
| `share-idle-failed-try1.txt` | 2회차 준비 중 `kafka-configs.sh` 조회가 실패해 멈춘 첫 시도(08:30 부하 평균 33, 바깥 빌드 표본 0). 3회를 처음부터 다시 돌림 |
| `ooo-crash-3-contaminated-try1.txt` | 바깥 빌드 표본 1개. 불일치 판정에는 넣었다(0) |

## 오염 처리

- `ext-build-2s.txt`: 2초마다 `epoch 바깥빌드수 0 부하평균`. 바깥 빌드는 CPU 20% 이상이면서 경로에 rustup · /target/ · go 툴체인(golang.org/toolchain, go-build) · Xcode ld가 있는 프로세스
- 행 단위 표(share-idle · share-start · share-grid · churn)는 행의 t0~t1 안에 표본이 하나라도 있으면 오염으로 보고, 칸마다 깨끗한 행 3개 이상일 때만 중앙값을 냈다
- 실행 전 기다림 조건은 처음 "부하 평균 8 아래 60초"였으나 macOS 보안 검사(syspolicyd · XprotectService)로 부하가 11~13에서 45분 내려오지 않아 12로 올렸다(`load.txt`에 기록). 오염 판정은 바꾸지 않았다
- 09:54~09:55에 같은 맥에서 의존성 조회 Gradle 명령을 한 번 돌렸다. share-grid 시작과 겹쳤을 수 있다(`load.txt`)
- 실행 스크립트 `run557.sh`
