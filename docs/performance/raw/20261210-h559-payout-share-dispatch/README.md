# #559 원자료: share group 지급 지시 경로

- `psd.txt`: `PayoutShareDispatchIntegrationTest` 세 번의 출력 줄(`PSD`). 맥에서 테스트 JVM, colima VM에서 MySQL 8.4 · apache/kafka:4.4.0
- 판정에서 틀린 두 측정의 값은 이 파일에 없다. 실패한 실행의 출력은 다음 실행이 덮어썼고 값은 이슈 #559 댓글에 남겼다
  - poll 뒤에 읽은 첫 측정: consumer 3개 1,005~1,014ms(assignment 15:09:35.240~35.241, 준비 15:09:36.246~36.255)
  - `MetricsReporter`로 바꾼 첫 실행: 첫 consumer 566ms에서 단언이 멈춤(나머지 두 값은 안 찍힘)
