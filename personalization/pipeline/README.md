# 파이프라인 (personalization/pipeline)

- 흐름: 원본 → 정규화 → Parquet
- `docs/04-storage.md`의 결정을 코드로 옮긴 것

## 실행

```bash
python3 personalization/pipeline/fetch_hm.py          # H&M parquet 9개, ~1.08GB
python3 personalization/pipeline/normalize_hm.py      # 정규화 + 품질 리포트

python3 personalization/pipeline/fetch_amazon.py      # Amazon_Fashion 리뷰+메타, ~0.52GB
python3 personalization/pipeline/normalize_amazon.py  # 정규화 + 품질 리포트 (+asin 함정 검증)

python3 personalization/pipeline/features_hm.py       # 시간 스플릿 + point-in-time 피처 + baseline + MAP@12
python3 personalization/pipeline/check_no_leakage.py  # 누출 회귀 테스트 (실패 시 종료 코드 1)

# ALS 학습·평가. implicit 이 필요해 venv 를 쓴다(`personalization/.venv`, .gitignore).
personalization/.venv/bin/python personalization/pipeline/train_als.py           # 스윕 4구성, 약 21분
personalization/.venv/bin/python personalization/pipeline/train_als.py f64-a10   # 하나만
ALS_EXCLUDE_SEEN=1 personalization/.venv/bin/python personalization/pipeline/train_als.py f64-a10  # 대조
```

- `train_als.py`는 채점기를 따로 만들지 않고 `features_hm.py`의 `split`·`map_at_k`를 import해 사용
  - 새로 만들면 기준선과의 비교가 성립하지 않기 때문
- 결과: [리포트](../docs/runs/hm-als-report.md)
  - 기준선을 넘지 못해 모델을 넣지 않음([ADR-048](../../docs/adr/ADR-048-als-model-not-adopted.md))
- 데이터는 `personalization/data/`에 쌓이고 커밋하지 않음(.gitignore)
- 리포트만 `personalization/docs/runs/`에 남음

## 측정에서 틀렸던 것

- MAP@12에서 미적중 고객을 평균에서 빼고 있었음
  - 처음 구현은 정답이 하나라도 맞은 고객만 모아 평균
  - 그 결과 `popular_recent7d`가 0.136
  - 정답이 있는 모든 고객(68,984명)을 기준으로 고치니 0.0087
  - 15배 부풀려진 숫자였음
- 두 번 걸림
  1. baseline마다 '평가 고객 수'가 달라서(4,436 / 1,457 / 5,081) 이상함을 알아챔
     - 같은 홀드아웃이라 달라질 수 없음
  2. 고친 뒤에도 숫자가 그대로여서 다시 의심
     - 원인: `reindex(fill_value=)`가 '새 라벨'만 채우고 기존 NaN은 채우지 못함
     - `fillna(0.0)`이 따로 필요했음
- 지표가 부풀려지면 모델 개선을 잘못 판단하므로 이 검사를 `check_no_leakage.py`와 함께 남김

## 원칙

1. 멱등: 이미 받은 파일은 크기로 확인해 건너뜀. 재실행이 같은 결과를 내야 함
2. 원본 보존: 정규화 결과를 따로 씀. 규칙이 틀렸다는 걸 나중에 알면 원본에서 다시 실행
3. 실측 기록: 품질 리포트의 수치는 스크립트가 원본에서 직접 계산. 손으로 적지 않음

## 정규화 주의점 (실측 근거)

| 항목 | 이유 |
|---|---|
| `article_id` `zfill(10)` | 원본 parquet이 `int64`라 앞의 0이 이미 사라짐(9자리). 이미지 파일명·`docs/00-data.md` 규칙과 맞춤 |
| `product_code` `zfill(7)` | 여기도 6자리로 들어옴. 10자리로 복원하면 값이 틀어짐 |
| `customer_id`는 그대로 | 64자 hex 문자열이라 자릿수 복원 대상이 아님 |
| `-1` → 결측 | `product_type_no` 등 번호 컬럼의 센티널을 결측으로 |
| `price`는 금액이 아님 | 실측 median 0.025 · max 0.59. 원장·정산의 KRW로 쓸 수 없음 |
| Amazon은 `parent_asin`으로 조인 | 실측: parent 100% vs asin 87.7%. asin으로 찾으면 12.3%가 조용히 유실됨 |

## 다음 (M1 나머지)

- 시간 스플릿과 point-in-time 피처 (#123)
- 커머스 `products` 승격(매핑은 `docs/04-storage.md` §3)
- 이미지 수집(린 슬라이스에서는 제외하고 필요해질 때 수행)
