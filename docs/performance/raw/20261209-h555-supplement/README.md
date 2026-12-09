# #555 보완 측정 원자료

예측과 판정 기준은 측정 전에 이슈 #555에 적었다. 해석은 ADR-088(원장), ADR-092(지급 펜싱), docs/37, payout-zombie.md, settlement-kafka-hol.md에 있다.

## 판정에 쓴 파일

| 파일 | 내용 | 환경 |
|---|---|---|
| `ledger-debit.txt` | 출금 핫 계정 5모양 × 잔액 넉넉 · 모자람 × 3회 | 맥 |
| `ledger-read.txt` | 바로 맞는 잔액 읽기 4방식 × 3회 | 맥 |
| `ledger-buffer-w32.txt`, `ledger-buffer-w64.txt` | 집계기 하나, 워커 32 · 64 × 3회 | 맥 |
| `share-grid.txt` | 확인 방식 격자 75행 + 대조군. 행 끝 두 열이 시작 · 끝 epoch | 컨테이너 |
| `churn.txt` | 새 프로토콜 rebalance 연타 4회. 행 끝 두 열이 epoch | 컨테이너 |
| `ooo-crash-{1,2,3}.txt` | 순서 밖 커밋 끊기, 회차마다 승인 지연 5초 · 60초 | 컨테이너 |

## 판정에 쓰지 않은 파일

| 파일 | 이유 |
|---|---|
| `ledger-debit-w32.txt` | 결과를 본 뒤 더 잰 탐색(워커 32). 다시 볼 조건의 근거로만 씀 |
| `*-unguarded-first*` | 바깥 빌드 감시를 넣기 전 첫 실행. 판정이 같아 비교용으로 둠 |
| `*-contaminated-try*` | 2초 표본(`rustc-2s.txt`)에 바깥 빌드가 잡혀 다시 돌린 실행. `ledger-debit-w32-contaminated-try1` · `try2` 는 다시 돌린 스크립트가 같은 이름으로 바꿔 첫 두 오염 실행(16:33 · 16:36)을 덮은 뒤의 17:04 · 17:07 실행 |
| `*-discarded*` | Modulith 최적화로 0줄이 되거나 다른 세션 rustc 부하(부하 평균 17~59)가 겹친 실행 |
| `share-grid-container-smoke-nodelay-{off,on}.gradle.txt` | 컨테이너로 옮긴 뒤 작은 시험. nodelay 를 켜면 소비자 그룹 P1 이 3.4 → 8.6건/s 로 #553 맥 실측과 같아짐 |

## 환경과 오염 처리

- `load.txt`: 단계마다 시작 · 끝 시각, 부하 평균, 바깥 빌드 표본 수, 중단 · 정정 기록
- `load-sampler.txt`: 감시를 넣기 전(15시대) 부하 평균 표본
- `rustc-2s.txt`: 2초마다 `epoch 바깥빌드수 0 부하평균`. 바깥 빌드는 CPU 20% 이상이면서 경로에 rustup · /target/ · Xcode ld 가 있는 프로세스
- 맥의 syspolicyd 가 17:37~22:33 동안 CPU 약 100%로 묶여 새 dylib · 새 실행 파일을 열지 못했다(테스트 JVM 이 lz4 JNI `System.load` 에서 멈춤). 격자 · 연타 · 끊기는 colima VM 안 `eclipse-temurin:21-jdk` 컨테이너에서 돌렸다(`dgradle.sh`, 스크립트 `run555t.sh`)
- 컨테이너에서는 테스트 JVM 에 `-Dsun.net.httpserver.nodelay=true` 를 줬다. 리눅스 loopback 에서 가짜 은행 서버 호출마다 약 40ms 가 붙었기 때문이다
- 격자와 연타는 행 단위로 가르고 칸마다 깨끗한 행 3개 이상일 때만 중앙값을 냈다. 끊기는 불일치 판정에 모든 시도를 넣고 시간 범위는 깨끗한 실행으로만 냈다. 셋 다 값을 보기 전에 정했다
