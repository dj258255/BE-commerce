# #559 원자료: 끊기 250건 다시 읽기 분해

- 커밋: 2112dd09(kafka-clients 3.8.1)에 `SettlementKafkaHolExperimentTest` 계측만 더함. 4.4.0 승격이 섞이지 않게 승격 전 커밋에서 돌렸다. 계측은 같은 PR에서 main에도 넣었다
- 명령: `experimentTest --tests *SettlementKafkaHolExperimentTest -Dhol.policies=OUT_OF_ORDER -Dhol.ooo.crash=true`
- 환경: 브로커 · MySQL은 colima k6 VM. 맥은 테스트 JVM이 맥에서 포트 전달로 붙고, 컨테이너는 같은 VM 안 `eclipse-temurin:21-jdk`에서 Gradle을 돌린다(`dgradle6.sh`)
- 순서: 맥 1 → 컨테이너 1 → 맥 2 … 컨테이너 5(`run559.sh`). 시작 전 60초 동안 부하 12 아래 · 바깥 빌드 0을 기다리고, 실행 중 바깥 빌드 표본이 하나라도 있으면 버리고 다시 돈다(최대 5번)

| 파일 | 내용 |
|---|---|
| `{mac,cont}-N.txt` | 깨끗한 회차의 `HOL-CRASH` · `HOL-SPLIT` 줄 |
| `*-discarded-tryN.txt` | 바깥 빌드와 겹쳐 버린 시도 12개. 판정에 쓰지 않음 |
| `load.txt` | 시도마다 시작 · 끝 시각, 종료 코드, 바깥 빌드 표본 수, 부하 |
| `ext-build-2s.txt` | 2초마다 `시각 바깥빌드수 0 부하(5분)` |
| `split559b.py` · `split.txt` | `HOL-CRASH`의 다시 읽을 건수로 칸을 나눈 집계와 그 출력 |

`HOL-SPLIT` 열: 지연(s) · 다시 읽기 끝 · 재배정 · 마지막 레코드를 가장 늦게 처리한 worker · 그 worker의 첫 레코드 · 마지막 레코드(이상 다시 읽기 시작 기준 ms) · DB 처리 합 · 커밋 합 · poll 합(ms) · 건수 · 커밋 수 · 건당 DB(µs) · 커밋당(ms) · 테스트 JVM → MySQL `select 1` 200번 왕복 p50 · p90(µs)

- poll 합은 첫 레코드를 기다린 poll을 포함해 첫 레코드 시간과 겹친다
- 버린 시도의 전체 테스트 출력(회당 약 340KB)은 저장소에 넣지 않았다
