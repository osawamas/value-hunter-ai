"""Compare normalized host replay against a same-session Java meter map."""
import json, sys, csv
from collections import Counter

def tier(m):
    if m is None: return 'pending'
    if len(m)<4 or any(type(x) is not int for x in m[:4]): raise ValueError('invalid meter')
    p,c,n,q=m[:4]
    if not (0<=p<=100 and 0<=c<=3 and n>=0 and q in (0,1,100)): raise ValueError('invalid meter values')
    if n<2: raise ValueError('nonformal meter supplied')
    return str(min(c, sum(p>=x for x in (60,75,85))))

def compare(replay, candidate):
    for k in ('day','source','quote_sha256'):
        if not replay.get(k) or replay[k]!=candidate.get(k): raise ValueError('mismatch '+k)
    rows=replay['rows']; meters=candidate['meters']; keys=set(); out=[]
    for r in rows:
        k=f"{r['exchange']}:{r['cik']}:{r['symbol']}"
        if k in keys or r['day']!=replay['day']: raise ValueError('duplicate or date mismatch')
        keys.add(k)
        a=r.get('baseline_meter'); b=meters.get(k)
        old,new=tier(a),tier(b)
        out.append(dict(key=k,symbol=r['symbol'],before=old,after=new,hold=r.get('baseline_hold') or '',before_budget=a[3] if a else '',after_budget=b[3] if b else ''))
    if set(meters)-keys: raise ValueError('candidate contains out-of-scope keys')
    return out

def summary(rows):
    a=Counter(r['before'] for r in rows); b=Counter(r['after'] for r in rows)
    return dict(scope=len(rows),before=dict(a),after=dict(b),added=sum(r['before']=='pending' and r['after']!='pending' for r in rows),lost=sum(r['before']!='pending' and r['after']=='pending' for r in rows),promoted=sum(r['before']!='pending' and r['after']!='pending' and int(r['after'])>int(r['before']) for r in rows),demoted=sum(r['before']!='pending' and r['after']!='pending' and int(r['after'])<int(r['before']) for r in rows))

if __name__=='__main__':
    r,c=(json.load(open(p)) for p in sys.argv[1:3]); rows=compare(r,c)
    with open(sys.argv[3],'w',newline='') as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0]));w.writeheader();w.writerows(rows)
    print(json.dumps(summary(rows),indent=2))
