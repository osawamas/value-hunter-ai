"""Host-side comparison of two independently exported runs. Not Android code."""
import hashlib, json, re, sys
from collections import Counter
from legacy_compare import tier

def digest(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()).hexdigest()

def verify(run):
    if run.get('schema') != 'vh-replay-v2': raise ValueError('unsupported schema')
    for k in ('day','source','quote_sha256','financial_sha256','scope_sha256','split_sha256','fx_sha256','history_sha256','settings_sha256','engine_sha'):
        v=run[k]
        if not isinstance(v,str) or not v: raise ValueError('missing '+k)
        if k.endswith('sha256') and not re.fullmatch('[0-9a-f]{64}',v): raise ValueError('invalid '+k)
    rows=run['rows']; indexed={}
    for row in rows:
        ex,cik,sym=(row[k] for k in ('exchange','cik','symbol'))
        if not isinstance(ex,str) or not ex or type(cik) is not int or cik<=0 or not isinstance(sym,str) or not sym or any(':' in x for x in (ex,sym)): raise ValueError('invalid identity')
        key=f'{ex}:{cik}:{sym}'
        if key in indexed or row['day']!=run['day']: raise ValueError('duplicate or date mismatch')
        if 'meter' not in row: raise ValueError('missing explicit meter '+key)
        if row['meter'] is None and not row.get('hold'): raise ValueError('missing hold '+key)
        tier(row['meter']); indexed[key]=row
    if not indexed or type(run['expected_scope_count']) is not int or len(indexed)!=run['expected_scope_count']: raise ValueError('incomplete scope')
    if digest(sorted(indexed))!=run['scope_sha256']: raise ValueError('scope digest mismatch')
    return indexed

def compare(before,after,manifest):
    a,b=verify(before),verify(after)
    # Manifest must be captured from the frozen target universe before either run.
    expected=manifest['keys']
    if len(set(expected))!=len(expected) or set(a)!=set(expected) or set(b)!=set(expected): raise ValueError('manifest scope mismatch')
    for k in ('day','source','quote_sha256','financial_sha256','scope_sha256','split_sha256','fx_sha256','history_sha256','settings_sha256','expected_scope_count'):
        if before[k]!=after[k] or before[k]!=manifest[k]: raise ValueError('input mismatch '+k)
    rows=[]
    for k in sorted(a):
        x,y=a[k],b[k]; m,n=x['meter'],y['meter']
        rows.append(dict(key=k,before=tier(m),after=tier(n),before_budget=m[3] if m else None,after_budget=n[3] if n else None,before_hold=x.get('hold'),after_hold=y.get('hold'),before_meter=m,after_meter=n))
    def counts(side): return dict(Counter(r[side] for r in rows))
    def budget(side): return dict(Counter(str(r[side]) for r in rows))
    return dict(scope=len(rows),before=counts('before'),after=counts('after'),before_budget=budget('before_budget'),after_budget=budget('after_budget'),added=sum(r['before']=='pending' and r['after']!='pending' for r in rows),lost=sum(r['before']!='pending' and r['after']=='pending' for r in rows),promoted=sum(r['before']!='pending' and r['after']!='pending' and int(r['after'])>int(r['before']) for r in rows),demoted=sum(r['before']!='pending' and r['after']!='pending' and int(r['after'])<int(r['before']) for r in rows),rows=rows)

if __name__=='__main__':
    with open(sys.argv[1]) as f: before=json.load(f)
    with open(sys.argv[2]) as f: after=json.load(f)
    with open(sys.argv[3]) as f: manifest=json.load(f)
    print(json.dumps(compare(before,after,manifest),ensure_ascii=False,indent=2))
