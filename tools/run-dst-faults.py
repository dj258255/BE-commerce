#!/usr/bin/env python3
"""결정적 시뮬레이션(#543)이 심은 결함을 몇 번째 시드에서 잡는지 잰다.

결함마다 운영 코드 한 곳을 잠깐 옛 동작(또는 흔한 실수)으로 바꾸고 dstTest 를 돌린 뒤, 바꾸기 전 내용으로
되돌린다. 운영 코드에 결함 스위치를 넣지 않으려고 이렇게 한다. git checkout 으로 되돌리지 않는 이유는 아직
커밋하지 않은 변경까지 지우기 때문이다.

사용: python3 tools/run-dst-faults.py [시드 수, 기본 1000]
환경: JAVA_HOME, DOCKER_HOST 등 dstTest 를 돌릴 수 있는 셸에서 실행한다.
"""
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "commerce/src/main/java/com/beomsu/becommerce"
SEEDS = int(sys.argv[1]) if len(sys.argv) > 1 else 1000

FAULTS = {
    "timeout-as-failure": (
        "응답이 없으면 실패로 확정한다(결과 모름을 두지 않는 흔한 실수)",
        "payment/PaymentService.java",
        "                payment.markUnknown(outcome.failReason());",
        "                payment.abort(outcome.failReason());",
    ),
    "restore-by-history": (
        "포인트 복원을 'RESTORE 이력이 있으면 skip'으로 되돌린다(이번에 고친 결함 1)",
        "point/PointService.java",
        "        long active = refundableAmount(orderNo);\n        if (active <= 0) {\n            return; // 풀 예약 없음",
        "        long active = historyRepository.existsByOrderNoAndType(orderNo, PointHistoryType.RESTORE) ? 0 : amount;\n        if (active <= 0) {\n            return; // 풀 예약 없음",
    ),
    "stale-settle": (
        "settle 의 현재 시도 확인을 뺀다(이번에 고친 결함 2)",
        "order/internal/CheckoutTx.java",
        "if (paymentId != null && !paymentService.isCurrentAttempt(orderNo, paymentId)) {",
        "if (false && paymentId != null && !paymentService.isCurrentAttempt(orderNo, paymentId)) {",
    ),
    "no-network-cancel": (
        "승인 뒤 재고 부족에서 망취소를 쌓지 않는다",
        "order/internal/CheckoutTx.java",
        "                if (cardAmount.minorUnit() > 0) {\n                    compensationService.enqueueNetworkCancel(",
        "                if (false) {\n                    compensationService.enqueueNetworkCancel(",
    ),
    "early-restore-on-unknown": (
        "결과 모름이면 포인트 예약을 미리 푼다(주석이 금지한 동작)",
        "order/internal/CheckoutTx.java",
        "        } else if (result.isUnknown()) {\n",
        "        } else if (result.isUnknown()) {\n            if (pointAmount > 0) {\n                pointService.restore(order.getUserId(), pointAmount, orderNo);\n            }\n",
    ),
}


def run(name):
    desc, rel, old, new = FAULTS[name]
    path = SRC / rel
    original = path.read_text()
    if original.count(old) != 1:
        return name, desc, "치환 대상이 1곳이 아님(코드가 바뀜)", None
    path.write_text(original.replace(old, new))
    try:
        proc = subprocess.run(
            ["./gradlew", "-p", "commerce", "dstTest", "--tests", "*invariantsHoldForEverySeed",
             f"-Ddst.seeds={SEEDS}", "--console=plain"],
            cwd=ROOT, capture_output=True, text=True)
    finally:
        path.write_text(original)
    out = proc.stdout + proc.stderr
    m = re.search(r"=== 위반 seed=(\d+) (\[.*?\])\n", out)
    if m:
        return name, desc, f"seed {m.group(1)}", m.group(2)[:200]
    if "DST seeds=" in out:
        return name, desc, f"{SEEDS}개 시드에서 못 잡음", None
    return name, desc, "실행 실패(컴파일 등)", out[-400:]


def main():
    rows = [run(n) for n in FAULTS]
    print(f"| 심은 결함 | 설명 | 처음 잡힌 시드 ({SEEDS}개 중) | 첫 위반 |")
    print("|---|---|---|---|")
    for name, desc, found, detail in rows:
        print(f"| {name} | {desc} | {found} | {detail or ''} |")


if __name__ == "__main__":
    main()
