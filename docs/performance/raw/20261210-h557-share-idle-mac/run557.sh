#!/bin/bash
set -u
cd ~/Desktop/pay-k5
export DOCKER_HOST=unix://$HOME/.colima/k5/docker.sock
export TESTCONTAINERS_RYUK_DISABLED=true
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
R=~/Desktop/pay-k5/docs/performance/raw/20261210-h557-share-idle-mac
mkdir -p $R
SCRATCH=${SCRATCH:-$SCRATCH}
SP=$SCRATCH
SAMP=$R/ext-build-2s.txt
# 2초마다 바깥 빌드(rustc · cargo) 수를 남긴다. 오염 판정은 이 신호로만 한다(결과 숫자로 고르지 않음)
# 바깥 작업 = 경로에 rustup · /target/ · go 툴체인(golang.org/toolchain, go-build)이 들어간 프로세스, 또는 Xcode ld 가운데 CPU 20% 이상(멈춰 있는 cargo 는 세지 않음)
ext() { ps -Ao pcpu=,command= | awk '$1>=20 && ($0 ~ /rustup|\/target\/|golang.org\/toolchain|go-build|XcodeDefault.xctoolchain\/usr\/bin\/ld/){n++} END{print n+0}'; }
( while true; do echo "$(date +%s) $(ext) 0 $(sysctl -n vm.loadavg | awk '{print $2}')" >> $SAMP; sleep 2; done ) &
SAMPLER=$!
trap "kill $SAMPLER 2>/dev/null" EXIT
wait_quiet() {
  ok=0
  while [ $ok -lt 30 ]; do  # 2초 × 30 = 60초 연속
    l=$(sysctl -n vm.loadavg | awk '{print $2}'); r=$(ext)
    if awk "BEGIN{exit !($l < 12)}" && [ "$r" = "0" ]; then ok=$((ok+1)); else ok=0; fi
    sleep 2
  done
}
extract() {
  python3 - "$1" "$2" <<'PY'
import sys,glob,re,html
task,out=sys.argv[1],sys.argv[2]
buf=[]
for f in sorted(glob.glob(f'commerce/build/test-results/{task}/TEST-*.xml')):
    s=open(f,encoding='utf-8').read()
    for m in re.finditer(r'<system-out><!\[CDATA\[(.*?)\]\]></system-out>',s,re.S):
        buf.append(m.group(1))
    for m in re.finditer(r'<failure message="(.*?)"',s,re.S):
        buf.append('FAILURE: '+html.unescape(m.group(1))[:2000])
keep=('SI','SS','DEBIT','READ','round=','===','shape','COLD','BUFFER','TPG','CH','HOL','FAILURE','TP ','SG ')
lines=[l for l in '\n'.join(buf).splitlines() if l.startswith(keep)]
open(out,'w').write('\n'.join(lines)+'\n')
open(out.replace('.txt','.full.txt'),'w').write('\n'.join(buf))
print(len(lines),'lines ->',out)
PY
}
lz4ok() {
  J=~/.gradle/caches/modules-2/files-2.1/at.yawk.lz4/lz4-java/1.11.2/3fe7cb28a7102752d77c3aa4e309ea76efe85def/lz4-java-1.11.2.jar
  until perl -e 'alarm 30; exec @ARGV' java -cp $J:$SCRATCH/lz4t T >/dev/null 2>&1; do
    echo "== $(date '+%H:%M:%S') lz4 네이티브 로드 30초 넘김(syspolicyd $(ps -Ao pcpu,command | awk '/syspolicyd/ && !/awk/{print $1}')%), 60초 뒤 다시" | tee -a $R/load.txt
    sleep 60
  done
}
step() {
  name=$1; task=$2; shift 2
  tries=${TRIES:-3}
  for try in $(seq 1 $tries); do
    wait_quiet
    t0=$(date +%s)
    echo "== $name 시도$try 시작 $(date '+%H:%M:%S') | $(uptime | sed 's/.*load/load/')" | tee -a $R/load.txt
    rm -rf commerce/build/test-results/$task
    ./gradlew -p commerce $task --rerun --console=plain -Dspring.modulith.test.skip-optimizations=true "$@" > $SP/$name.gradle.txt 2>&1
    code=$?
    t1=$(date +%s)
    seen=$(awk -v a=$t0 -v b=$t1 '$1>=a && $1<=b && ($2>0 || $3>0){n++} END{print n+0}' $SAMP)
    n=$(extract $task $R/$name.txt)
    echo "== $name 시도$try 끝 $(date '+%H:%M:%S') 종료코드 $code 바깥빌드표본 $seen | $n | $(uptime | sed 's/.*load/load/')" | tee -a $R/load.txt
    if [ "$seen" = "0" ] || [ "${PERROW:-0}" = "1" ]; then
      [ -d commerce/build/zb-share-logs ] && mkdir -p $SP/h557-share-logs/$name && cp commerce/build/zb-share-logs/* $SP/h557-share-logs/$name/ 2>/dev/null
      rm -rf commerce/build/zb-share-logs
      return
    fi
    mv $R/$name.txt $R/$name-contaminated-try$try.txt; mv $R/$name.full.txt $R/$name-contaminated-try$try.full.txt
    rm -rf commerce/build/zb-share-logs
  done
}
lz4ok
PERROW=1 step share-idle experimentTest --tests '*PayoutShareGroupExperimentTest.shareIdle' -Dzb.jmx.port=19999 -Dzb.si.rounds=3
PERROW=1 step share-start experimentTest --tests '*PayoutShareGroupExperimentTest.shareStart' -Dzb.ss.rounds=5
PERROW=1 step share-grid experimentTest --tests '*PayoutShareGroupExperimentTest.throughputGrid' -Dzb.tp.rounds=5
PERROW=1 step churn experimentTest --tests '*PayoutShareGroupExperimentTest.churn' -Dzb.churn.rounds=4
for i in 1 2 3; do
  TRIES=5 step ooo-crash-$i experimentTest --tests '*SettlementKafkaHolExperimentTest' -Dhol.policies=OUT_OF_ORDER -Dhol.ooo.crash=true
done
echo "== 모두끝 $(date '+%H:%M:%S')" | tee -a $R/load.txt
