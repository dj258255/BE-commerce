#!/bin/bash
set -u
cd ~/Desktop/pay-k6h
export DOCKER_HOST=unix://$HOME/.colima/k6/docker.sock
export TESTCONTAINERS_RYUK_DISABLED=true
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
R=~/Desktop/pay-k6h/docs/performance/raw/20261210-h559-hol-250-split
SP=$SCRATCH
SAMP=$R/ext-build-2s.txt
# 바깥 빌드 = CPU 20% 이상이면서 경로에 rustup · /target/ · go 툴체인 · Xcode ld 가 있는 프로세스(#557과 같음)
ext() { ps -Ao pcpu=,command= | awk '$1>=20 && ($0 ~ /rustup|\/target\/|golang.org\/toolchain|go-build|XcodeDefault.xctoolchain\/usr\/bin\/ld/){n++} END{print n+0}'; }
( while true; do echo "$(date +%s) $(ext) 0 $(sysctl -n vm.loadavg | awk '{print $2}')" >> $SAMP; sleep 2; done ) &
SAMPLER=$!
trap "kill $SAMPLER 2>/dev/null" EXIT
wait_quiet() {
  ok=0
  while [ $ok -lt 30 ]; do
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
keep=('HOL','FAILURE')
lines=[l for l in '\n'.join(buf).splitlines() if l.startswith(keep)]
open(out,'w').write('\n'.join(lines)+'\n')
open(out.replace('.txt','.full.txt'),'w').write('\n'.join(buf))
print(len(lines),'lines ->',out)
PY
}
step() {
  name=$1; env=$2
  for try in 1 2 3 4 5; do
    wait_quiet
    t0=$(date +%s)
    echo "== $name 시도$try 시작 $(date '+%H:%M:%S') | $(uptime | sed 's/.*load/load/')" | tee -a $R/load.txt
    rm -rf commerce/build/test-results/experimentTest
    args="-p commerce experimentTest --tests *SettlementKafkaHolExperimentTest --rerun --console=plain -Dspring.modulith.test.skip-optimizations=true -Dhol.policies=OUT_OF_ORDER -Dhol.ooo.crash=true"
    if [ "$env" = "mac" ]; then ./gradlew $args > $SP/$name.gradle.txt 2>&1; else /bin/bash $SP/dgradle6.sh $args > $SP/$name.gradle.txt 2>&1; fi
    code=$?
    t1=$(date +%s)
    seen=$(awk -v a=$t0 -v b=$t1 '$1>=a && $1<=b && ($2>0 || $3>0){n++} END{print n+0}' $SAMP)
    n=$(extract experimentTest $R/$name.txt)
    echo "== $name 시도$try 끝 $(date '+%H:%M:%S') 종료코드 $code 바깥빌드표본 $seen | $n | $(uptime | sed 's/.*load/load/')" | tee -a $R/load.txt
    if [ "$seen" = "0" ] && [ "$code" = "0" ]; then return; fi
    mv $R/$name.txt $R/$name-discarded-try$try.txt; mv $R/$name.full.txt $R/$name-discarded-try$try.full.txt
  done
}
echo "== $(date '+%H:%M') #559 끊기 250건 분해. 커밋 2112dd09(kafka-clients 3.8.1) + 계측. 브로커 · MySQL 은 colima k6 VM, 맥과 컨테이너(같은 VM 안 eclipse-temurin:21) 번갈아" | tee -a $R/load.txt
for i in 1 2 3 4 5; do
  step mac-$i mac
  step cont-$i cont
done
echo "== 모두끝 $(date '+%H:%M:%S')" | tee -a $R/load.txt
