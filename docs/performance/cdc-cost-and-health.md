# CDC poll.interval.ms 의 비용과 커넥터 감시 (#252)

`poll.interval.ms=100` 은 500 보다 Connect 컨테이너 CPU 를 한 코어의 1.0~2.5%p 더 쓰고, 지연 p95 를 478ms 에서 97ms 로 줄인다.
- MySQL CPU 는 poll 값과 무관했다.
- 기준(5%p 미만)대로 100 을 유지한다.
- 커넥터 감시는 상태(Connect REST)와 흐름(하트비트 나이)을 따로 본다.
- 판정 기준은 [이슈 #252](https://github.com/dj258255/BE-commerce/issues/252)에 측정 전에 적었다.

E1b 에서 `poll.interval.ms` 를 500 → 100 으로 줄여 lag p95 를 1,944ms → 13ms 로 만들었다(트러블슈팅 기록 열린 항목 8). 그 대가는 재지 않았다.
- 그리고 커넥터를 감시하는 것이 없었다.
- E1b 에서 커넥터가 `RUNNING` 인 채 안에서 재시작만 돌던 일이 있었다.

## A. poll.interval.ms 의 비용

### 방법

- `catalog-cdc` 커넥터(#246) 하나. poll 값만 바꿔 다시 등록한다.
  - 앱은 띄우지 않는다
- 조용한 구간 60초, 변경 구간 60초(상품 가격을 초당 50건 바꾼다). 변경마다 가격을 고유하게 써서 토픽 레코드와 커밋을 짝짓는다
- CPU 는 `docker stats` 의 컨테이너 CPU(100% = 한 코어)를 2초마다 찍은 평균이다
- 지연은 커밋 시각 → 토픽 레코드 시각(Connect 프로듀서가 붙인 CreateTime)이다.
  - 컨슈머 지연은 빠진다
- 두 번 돌렸다.
  - 1차는 poll 100 구간에 이 저장소의 컴파일이 겹쳤을 수 있어 2차를 아무것도 안 돌리는 상태에서 다시 돌렸다

### 결과

| poll.interval.ms | 회차 | Connect CPU 조용 | Connect CPU 변경 중 | MySQL CPU 조용 | MySQL CPU 변경 중 | 보냄/받음 | 지연 p50 | 지연 p95 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 100 | 1 | 2.5% | 7.7% | 0.8% | 8.5% | 3001/3001 | 52ms | 97ms |
| 100 | 2 | 3.0% | 10.0% | 0.8% | 8.1% | 3001/3001 | 51ms | 97ms |
| 500 | 1 | 1.5% | 5.7% | 0.8% | 9.6% | 3001/3001 | 253ms | 478ms |
| 500 | 2 | 1.6% | 7.5% | 0.8% | 9.1% | 3001/3001 | 253ms | 478ms |
| 1000 | 1 | 1.1% | 2.8% | 0.8% | 9.7% | 3001/3001 | 503ms | 953ms |
| 1000 | 2 | 1.3% | 4.0% | 0.8% | 9.5% | 3001/3001 | 499ms | 951ms |

- **판정 기준(poll 100 이 500 대비 Connect CPU 5%p 미만)**: 조용할 때 +1.0 · +1.4%p, 변경 중 +2.0 · +2.5%p. 통과. 100 을 유지한다
- 비용은 Connect 에만 생긴다.
  - MySQL CPU 는 poll 값과 상관이 없었다.
  - binlog 는 커넥터가 흘려받는다.
    - DB 를 폴링하지 않는다.
  - `poll.interval.ms` 는 커넥터 안의 큐를 몇 ms 마다 비우는가다
- 지연은 poll 값의 절반·전체로 거의 정확히 맞는다(p50 ≈ poll/2, p95 ≈ poll). 대기가 지연을 정한다는 E1b 의 결론과 같다
- CPU 는 회차 사이에 변경 중 값이 2%p 안팎 흔들렸다.
  - 판정은 두 회차 모두에서 성립했다

- E1b 의 13ms 와 여기의 97ms 는 잰 것이 다르다.
- E1b 의 lag 는 읽는 쪽이 최대 100ms 기다린 뒤 읽은 컨텍스트가 얼마나 낡았는가(`stalenessMs`)이고 도착률 8/s 였다.
- 여기는 커밋 → 토픽 레코드 시각이고 도착률 50/s 다.
- 같은 poll 에서도 무엇을 재는가에 따라 숫자가 갈린다.

## B. 커넥터 감시: 떠 있는지와 흐르는지

### 만든 것

- `CdcHealthMonitor`(`cdc` 모듈): Connect REST(`/connectors?expand=status&expand=info`)를 30초마다 읽어 커넥터와 모든 태스크가 `RUNNING` 이면 `cdc_connector_running{connector}=1`. 하트비트 토픽(`__debezium-heartbeat.<topic.prefix>`)의 마지막 레코드 나이를 `cdc_heartbeat_age_seconds{connector}` 로 낸다.
  - `app.cdc.health.connect-url` 을 줄 때만 뜬다
- 커넥터 두 개에 `heartbeat.interval.ms=10000` 을 켰다.
  - SMT 에 조건(predicate)을 붙였다.
  - 두 커넥터 모두 `.*` 를 한 토픽으로 보내고 키를 `product_id`·`userId` 로 만들어서, 하트비트 레코드가 그대로 들어가면 데이터 토픽에 섞이고 키 변환에서 깨진다
- 알림 규칙(`monitoring/alert-rules.yml` 의 `cdc` 그룹): `CdcConnectorNotRunning`(0 이 1분), `CdcHeartbeatStale`(60초 초과가 2분), `CdcConnectUnreachable`(2분). promtool 테스트에 조용할 때 안 울리는 경우를 넣었다

### 조용할 때 하트비트가 오는가 (규칙을 정하기 전에 확인)

- 온다.
- 다만 설정한 10초 대신 약 48~49초마다다(DB 가 완전히 조용할 때 2분 동안 30 · 79 · 127초에 찍혔다). 10초 간격은 binlog 이벤트를 처리할 때의 값이다.
- ~~조용할 때의 간격을 무엇이 정하는지는 확인하지 못했다~~ → #358 에서 확인했다: keep-alive 간격(기본 60초) × 0.8 = 48초.
- keep-alive 15 · 30초에서 12.0 · 24.0초였고, `heartbeat.interval.ms` 를 3초로 줄여도 48초였다([ADR-059](../adr/ADR-059-cdc-poll-and-health.md) 끝 절). 캡처하지 않는 표의 변경도 하트비트를 일으켰다.

### 장애를 넣어 본 결과

커넥터를 toxiproxy 뒤의 MySQL 에 붙이고 앱(감시 켬)을 띄워 5초마다 지표와 Connect REST 상태를 찍었다.

| 구간 | 길이 | Connect REST 상태 | running 최소 | 하트비트 나이 최대 | running=0 까지 | 나이 > 60 까지 | 회복까지 |
|---|---:|---|---:|---:|---:|---:|---:|
| 조용함 | 150초 | RUNNING | 1 | 51초 | — | — | — |
| DB 연결을 조용히 막음 | 300초 | 내내 RUNNING | 1 | 325초 | — | 39초 | — |
| 막힘을 풂 | 90초 | RUNNING | 1 | — | — | — | 39초 |
| 커넥터 pause | 120초 | PAUSED | 0 | 121초 | 11초 | 61초 | — |
| resume | 60초 | RUNNING | — | 48초 | — | — | 8초 |

- E1b 의 증상이 재현됐다.
  - DB 연결을 5분 막는 동안 Connect REST 는 내내 `RUNNING` 이었고 상태 지표는 한 번도 0 이 되지 않았다.
  - 커넥터 로그에는 약 58초 뒤부터 binlog 클라이언트가 약 70초 간격으로 재연결을 시도한 기록만 남았다.
  - 상태만 보는 감시였다면 5분을 통째로 놓쳤다
- 하트비트 나이가 그것을 잡았다.
  - 막은 뒤 39초에 60초를 넘었다.
  - 알림은 `for: 2m` 이 더해져 약 2분 40초 뒤에 울린다
- pause 는 상태 지표가 잡았다(11초). 두 지표가 다른 장애를 잡는다
- 조용할 때 나이 최대가 51초라 문턱 60초와의 여유가 9초다.
  - `for: 2m` 이 한 번 튀는 것은 걸러 주지만, 조용할 때 간격이 더 길어지는 환경이면 문턱을 올려야 한다

## 한계

- CPU 는 로컬 컨테이너(Apple M2 Pro, 32GB)의 값이다.
  - 커넥터 하나, 초당 50건까지만 쟀다
- 막힘은 toxiproxy 로 만든 것이다.
  - E1b 의 실제 원인(MySQL 8.4 비호환)과 같은 경로인지는 모른다.
  - 같은 것은 "상태는 RUNNING, 흐름은 없음"이라는 겉모습이다
- 감시는 앱 인스턴스마다 돈다.
  - 인스턴스가 여럿이면 같은 알림이 인스턴스 수만큼 계산된다(규칙이 `min`·`max` 로 묶는다)

## 재현

```bash
./gradlew -p commerce bootJar
bash tools/run-cdc-poll-cost.sh            # A. poll 100 · 500 · 1000
bash tools/run-cdc-health-probe.sh         # B. 조용함 → 막음 → 풂 → pause → resume
```
