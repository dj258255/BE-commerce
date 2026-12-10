import glob,os,statistics as st
R=os.path.dirname(os.path.abspath(__file__))
rows=[]
for f in sorted(glob.glob(R+'/*-[0-9].txt')):
    env=os.path.basename(f).split('-')[0]; crash=[];split=[]
    for l in open(f):
        c=[x.strip() for x in l.split('|')[1:-1]]
        if l.startswith('HOL-CRASH |'): crash.append(c)
        if l.startswith('HOL-SPLIT |'): split.append(c)
    for a,b in zip(crash,split):
        assert a[0]==b[0]
        rows.append(dict(env=env,f=os.path.basename(f),lag=int(a[0]),reread=int(a[3]),join=int(a[4]),end=int(a[5]),post=int(a[6]),already=int(a[7]),
            crit=int(b[3]),first=int(b[4]),last=int(b[5]),db=float(b[6]),commit=float(b[7]),poll=float(b[8]),recs=int(b[9]),perdb=float(b[11]),rtt=int(b[13])))
def show(lab,cond):
    print('==',lab)
    med={}
    for env in ('mac','cont'):
        L=[r for r in rows if r['env']==env and cond(r)]
        if not L: print(env,'0회'); continue
        for r in L: print(f"  {env} {r['f']:<10} 지연{r['lag']:>2} 다시읽을 {r['reread']:>4} | 재배정 {r['join']:>3} 끝 {r['end']:>4} 뒤 {r['post']:>4} | 마지막worker {r['recs']:>4}건 첫 {r['first']:>3} DB합 {r['db']:6.1f} 커밋 {r['commit']:4.1f} poll {r['poll']:5.1f} 나머지 {r['last']-r['first']-r['db']-r['commit']-r['poll']:6.1f} | 건당DB {r['perdb']:5.0f}µs rtt {r['rtt']}")
        med[env]={k:st.median([r[k] for r in L]) for k in ('end','post','join','first','db','commit','poll','perdb','rtt','recs')}
        print(f"  {env} 중앙값({len(L)}회)", {k:round(v,1) for k,v in med[env].items()})
    if len(med)==2:
        dp=med['mac']['post']-med['cont']['post']; ddb=med['mac']['db']-med['cont']['db']; df=med['mac']['first']-med['cont']['first']
        print(f"  재배정 뒤 읽기 차이 {dp} | DB합 차이 {ddb:.1f} = {ddb/dp*100:.0f}% | 첫 레코드 차이 {df} = {df/dp*100:.0f}%")
show('다시 읽을 건수 ~250 (200~400)', lambda r: 200<=r['reread']<400)
show('다시 읽을 건수 ~1000 (800 이상)', lambda r: r['reread']>=800)
show('그 밖', lambda r: not(200<=r['reread']<400 or r['reread']>=800))
