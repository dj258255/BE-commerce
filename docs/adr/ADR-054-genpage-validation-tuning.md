# ADR-054. GenPage 검증 기간 재튜닝

- 상태: 대체됨(ADR-053). 기각 유지(기본값 꺼짐). 본문은 ADR-053의 "검증 기간 재튜닝" 절로 옮겼다
- 날짜: 2026-09-24
- 관련: `personalization/pipeline/train_genpage.py`(`GENPAGE_MODE=validate|final`),
  [리포트](../../personalization/docs/runs/hm-genpage-report.md), [ADR-053](ADR-053-genpage-mini-not-default.md), [ADR-060](ADR-060-genpage-serves-purchases.md), 이슈 #242

## 요약

- ADR-053은 같은 홀드아웃을 보고 세 번 골라 선의 90%에서 멈췄다.
- 이 ADR은 검증 기간(2020-09-09 ~ 15)을 따로 떼고 다시 튜닝했다.
  - 고른 설정(차원 64, 6에폭)의 홀드아웃 MAP@12는 0.020930이다.
  - 선(0.023354)의 89.6%라 넘지 못했다.
  - 결론이 튜닝 방식에 기대지 않으므로 기본값은 꺼진 채로 둔다.
- 재구매 우선 + 모델 채우기는 홀드아웃 0.023779로 규칙보다 1.8% 높았다.
  - 구매 이력이 서빙 입력에 없어 후보에서 뺐고 ADR-060에서 서빙 경로로 다시 쟀다.
- 측정 방법, 표, 함께 드러난 결함, 다시 볼 조건은 [ADR-053](ADR-053-genpage-mini-not-default.md)에 있다.
