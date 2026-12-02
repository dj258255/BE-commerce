# 00. 데이터 계약과 품질

- 실측 전에 쓸 것, 만들 것, 조인하지 않을 것을 고정함
- 실험이 끝나면 이 문서의 추정을 실측으로 대체함
- 추정과 실측은 문장에서 구분함

## 1. 두 코퍼스

| | H&M Personalized Fashion Recommendations | Amazon Reviews 2023 |
|---|---|---|
| 성격 | 주 코퍼스: 구매 이력 + 상품 + 이미지 | 보조: 리뷰 텍스트·메타 |
| 상호작용 | 31.8M 구매 (암묵적 양성) | 571.5M 리뷰 (명시적 평점) |
| 사용자 | 1.37M | 54.5M |
| 아이템 | 105,542 | 48.2M |
| 이미지 | 105,542장 (512×512) | URL만 (일부 만료) |
| 기간 | 2018-09-20 ~ 2020-09-22 (실측) | 1996-05 ~ 2023-09 |

- 실제 사용 범위는 H&M 전체 + Amazon_Fashion 한 카테고리
  - Amazon 전체는 수백 GB라 쓰지 않음
- 실측 수치: [품질 리포트](runs/hm-quality-report.md) · [Amazon 리포트](runs/amazon-quality-report.md)
- H&M을 주 코퍼스로 둔 이유
  - 사용자·아이템·이미지·시간순 상호작용이 한 곳에 있음
  - 패션은 이미지가 의미를 가져 콘텐츠 기반 콜드스타트를 실제로 실험할 수 있음

## 2. H&M 파일과 조인

| 파일 | 필드 | 잇는 키 |
|---|---|---|
| `transactions_train.csv` | `t_dat`, `customer_id`, `article_id`, `price`, `sales_channel_id` | `customer_id` ↔ `article_id` |
| `articles.csv` | `article_id`, `product_code`, `prod_name`, `product_type_no/name`, `product_group_name`, `graphical_appearance_no/name`, `colour_group_code/name`, `perceived_colour_value_id/name`, `perceived_colour_master_id/name`, `department_no/name`, `index_code/name`, `index_group_no/name`, `section_no/name`, `garment_group_no/name`, `detail_desc` | `article_id` |
| `customers.csv` | `customer_id`, `FN`, `Active`, `club_member_status`, `fashion_news_frequency`, `age`, `postal_code` | `customer_id` |
| `images/` | jpg 105,542장 | 파일명 = `article_id` |

- 조인은 `transactions`를 통해서만 가능
- `articles`↔`customers` 사이에 FK 없음
- user-item 행렬의 유일한 근거는 `transactions`

## 3. H&M 함정

| 함정 | 문제 | 대응 | 실측 |
|---|---|---|---|
| `article_id`가 10자리 zero-padded | 원본 parquet이 `int64`라 앞의 0이 이미 사라짐(9자리) | `zfill(10)`으로 복원 | 105,542건 전부 9자리, 복원 필요 확인 |
| `product_code`는 7자리 | 10자리로 복원하면 값이 틀어짐 | `zfill(7)` | 47,224개, 상품당 variant 평균 2.23 |
| `price`가 통화 금액이 아님 | 상대가라 돈으로 쓰면 틀림 | 금액 피처로 쓰지 않음 | median 0.025 · max 0.59 (원화 금액일 수 없음) |
| 구매만 있음(암묵적 양성) | 노출/클릭이 없어 네거티브 정의가 임의적 | 네거티브 샘플링을 명시하고 기록 | N/A |
| 재구매가 많음 | 같은 `article_id` 반복이 성과를 부풀림 | repeat-aware 지표를 함께 확인 | 재구매 거래 25.16% |
| 시간 드리프트 | 랜덤 스플릿은 미래를 누출 | 시간 스플릿(홀드아웃 = train 종료 다음 주) | 2018-09-20 ~ 2020-09-22 |
| `product_code` = variant 묶음 | 사이즈·색이 다른 article이 같은 product | 집계 단위를 명시(article 기준) | variant 평균 2.23개 |
| 결측이 `-1`·`Unknown` 센티널 | 값처럼 들어옴 | 로드 시 센티널을 결측으로 변환 | 번호 컬럼에서 확인 |
| `age` 결측, `postal_code` 마스킹 | 인구통계 피처가 반쪽 | 결측률을 함께 기록 | `age` 1.16% 결측(중앙값 32) |
| 거래 없는 상품 존재 | 콜드스타트가 실재 | 텍스트·이미지 신호로만 추천 | 거래 없는 상품 995개, 고객 9,699명 |

## 4. Amazon 사용처

- 아이템 조회 경로: `parent_asin`(리뷰) → `parent_asin`(메타)
  - `asin`으로 찾으면 안 됨
  - 공식 문서가 "메타는 parent ID로 찾으라"고 명시
  - 일부 아이템은 메타가 아예 없음
- 함정을 실측함
  - `parent_asin`으로 찾으면 리뷰의 100%가 메타를 찾음
  - `asin`으로 찾으면 87.7%만 찾아 12.3%가 조용히 유실됨

| 함정 | 대응 | 실측 (Amazon_Fashion) |
|---|---|---|
| `asin` ≠ `parent_asin` | 메타는 `parent_asin`으로 조회 | parent 100% · asin 87.7% |
| `price`는 수집 시점 가격(USD) | 시계열이 아님. H&M 정규화 가격과 비교 불가 | price 있는 메타 6.08%(0.01~13,000) |
| 카테고리 문자열 계층이 파편화 | 문자열을 그대로 신뢰하지 않음 | `categories`가 채워진 메타 0%: 이 카테고리에선 사용 불가 |
| `details` 키가 제각각 | 정규화하지 않고 원문 유지 | 키 평균 3.15개 |
| 리뷰 다국어·스팸, `helpful_vote` 편향 | 필터 없이 품질 판단에 쓰지 않음 | 비ASCII 11.14%, helpful_vote 0인 리뷰 80.22% |
| 전체는 수백 GB | `Amazon_Fashion`만 사용 | 리뷰 2,500,939 · 사용자 2,035,490 |

- 용도: H&M 신규 article(거래 없음)의 콜드스타트에 텍스트 신호를 얹음
- 두 코퍼스를 하나의 카탈로그로 합치지 않음
  - 공통 ID가 없음
  - 억지로 합치면 서사만 흐려짐
- 가져올 수 있는 것이 적음
  - 이 카테고리는 카테고리 메타 0%, 가격 메타 6%
  - 쓸 수 있는 것은 리뷰 텍스트와 평점뿐이라 "텍스트 보조"가 정확한 역할

## 5. 합성 데이터

- 공개 데이터에 없는 것은 만들되 명확히 표시함
- 합성이 없으면 실험 자체가 불가능함
- 실데이터와 섞지 않음

| 합성 대상 | 필요한 이유 | 표시 |
|---|---|---|
| impression(노출) | 구매만으로는 반사실 평가 불가 | `_synthetic: true` |
| session | 홈 요청의 컨텍스트 | `_synthetic: true` |
| 재고·판매상태 | 제약 검증 실험(M4) | `_synthetic: true` |

## 6. 규모·디스크 예산

| 항목 | 크기 | 근거 |
|---|---|---|
| H&M 표 데이터 3종 | ~1.08 GB (parquet) | 실측(HF 미러) |
| H&M 이미지 105,542장 | ~3~6 GB | 추정(장당 30~60KB) |
| Amazon_Fashion 리뷰+메타 | 0.48 GB (gz) | 실측(HEAD) |
| 파생물(피처·인덱스·실험 로그) | 원본의 2~5배 | 추정 |

- 린 슬라이스(이미지 제외)는 5GB 이내에서 시작
- 이미지는 콘텐츠 기반 콜드스타트 단계에서 추가
