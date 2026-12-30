import concurrent.futures as cf
import datetime as dt
import json
import os
import pathlib
import re
import shlex
import subprocess as sp
import sys
import time

ROOT = pathlib.Path(os.environ['GDD_HOST_DIR'])
CLIENT = os.environ['GDD_CLIENT_DIR']
SCHEMA = os.environ['GDD_SCHEMA']
JAR = os.environ['GDD_JDBC_JAR']
SWITCH_TARGET = os.environ['GDD_SWITCH_TARGET']
KEYS = ['ENT' + os.environ['GDD_RUN_ID'] + 'K' + str(i) for i in range(1, 21)]
RESUME = ROOT / 'inventory-post-recovery.json'

if not __debug__:
    raise RuntimeError('Run with Python assertions enabled.')
DBS={i:'orcl{0}cdb_orcl{0}pdb'.format(i) for i in (1,2,3)}

def log(msg):
    print(dt.datetime.now(dt.timezone.utc).isoformat(timespec='milliseconds'),msg,flush=True)

def call(cmd, expected=0, show=False, timeout=180):
    cp=sp.run(cmd, stdout=sp.PIPE, stderr=sp.STDOUT,
              universal_newlines=True, timeout=timeout)
    if show or cp.returncode!=expected:
        print(cp.stdout.strip(),flush=True)
    if cp.returncode!=expected:
        raise RuntimeError('exit {} expected {} from {}'.format(cp.returncode,expected,cmd[:4]))
    return cp.stdout.strip()

def pod(*args, **kwargs):
    return call(['sudo','podman']+list(args),**kwargs)

def cli(command):
    out=pod('exec','gsm1','bash','-lc','gdsctl '+command,timeout=65)
    if re.search(r'GSM-\d{5}|ORA-\d{5}',out):
        raise RuntimeError(out)
    return out

def java(*args, **kwargs):
    command = ['java', '-Dgdd.clientDir=' + CLIENT, '-Dgdd.schema=' + SCHEMA,
               '-cp', '.:' + JAR, 'Enterprise'] + [str(arg) for arg in args]
    cmd = 'cd ' + shlex.quote(CLIENT) + ' && ' + ' '.join(map(shlex.quote, command))
    return pod('exec','-u','oracle','appclient','bash','-lc',cmd,
               show=kwargs.get('show',True),expected=kwargs.get('expected',0),timeout=240)

def shard_state(i):
    return pod('inspect','--format','{{.State.Status}}','shard'+str(i))

def ru_state(ru):
    records={}
    for line in cli('status ru -ru '+str(ru)).splitlines():
        m=re.match(r'(orcl([123])cdb_orcl[123]pdb)\s+(\d+)\s+(Leader|Follower)\s+(.*)',line.strip(),re.I)
        if m:
            records[int(m[2])]=(m[4].upper(),m[5].split()[-1].upper())
    return records

def ru_leader(ru):
    return next(i for i,(role,_) in ru_state(ru).items() if role=='LEADER')

def summary(ru):
    return 'RU {} {}'.format(ru, ' '.join('S{}={}/{}'.format(i,*x) for i,x in sorted(ru_state(ru).items())))

def wait_for(fn, reason, seconds=115):
    start=time.monotonic()
    while time.monotonic()-start<seconds:
        try:
            value=fn()
            if value: return value
        except Exception as ex:
            last=str(ex)
        time.sleep(3)
    raise RuntimeError('Timed out waiting for '+reason+' '+locals().get('last',''))

def all_healthy():
    lines=cli('status ru -sort').splitlines()
    return sum(bool(re.match(r'orcl[123]cdb_orcl[123]pdb\s+\d+\s+(Leader|Follower)\s+.*\bOk\s*$',x.strip(),re.I)) for x in lines)==18

def locate(key):
    info=cli('config chunks -key '+key+' -table_family '+SCHEMA+'.ENTERPRISE_EVENTS')
    chunk=int(re.search(r'^\s*(\d+)\s+CHUNK_',info,re.M)[1])
    positions=cli('status ru -show_chunks').split('Replication units')[0]
    for ru,low,high in re.findall(r'^\s*(\d+)\s+(\d+)\s+(\d+)\s*$',positions,re.M):
        if int(low)<=chunk<=int(high): return int(ru),chunk
    raise RuntimeError('missing chunk-to-RU map for chunk '+str(chunk))

def routes(*keys):
    out=java('route',*keys,show=False)
    found={key:int(i) for key,i in re.findall(r'ROUTE (\w+) ORCL([123])PDB',out)}
    if len(found)!=len(keys):
        raise RuntimeError('incomplete JDBC routes '+out)
    return found

def pick():
    baseline=routes(*KEYS)
    a=KEYS[0]
    b = next((k for k in KEYS[1:] if baseline[k] != baseline[a]), None)
    if b is None:
        raise RuntimeError('Two distinct baseline leaders are required. Check GDSCTL placement before proceeding.')
    data=[]
    for k in (a,b):
        ru,chunk=locate(k)
        assert ru_leader(ru)==baseline[k]
        log('KEY {} chunk={} RU={} baseline_leader=Shard{}'.format(k,chunk,ru,baseline[k]))
        data.append((k,ru,baseline[k]))
    return data

def stop(i):
    log('STOP REQUEST Shard{}'.format(i))
    pod('stop','shard'+str(i),show=True,timeout=60)
    assert shard_state(i)=='exited'
    log('OFFLINE CONFIRMED Shard{} exited'.format(i))

def recover(i):
    if shard_state(i)!='running':
        log('START REQUEST Shard{}'.format(i))
        pod('start','shard'+str(i),timeout=60)
    wait_for(all_healthy,'all 18 RU members')
    log('RECOVERY CHECK all 18 RU members OK')

def parallel(*items):
    with cf.ThreadPoolExecutor(max_workers=len(items)) as pool:
        futures=[pool.submit(fn,*args) for fn,args in items]
        return [future.result() for future in futures]

def traffic_check(a,b):
    akey,aru,old=a
    bkey,bru,control=b
    routed=routes(akey,bkey)
    assert shard_state(old)=='exited'
    assert routed[akey]!=old and routed[bkey]==control
    assert ru_leader(aru)==routed[akey] and ru_leader(bru)==control
    log('OFFLINE topology A '+summary(aru))
    log('OFFLINE topology B '+summary(bru))
    assert shard_state(old)=='exited'
    log('OFFLINE keyed JDBC and GDSCTL agree A Shard{} -> Shard{}; B Shard{} unchanged'.format(old,routed[akey],control))

def payment():
    a,b=pick()
    x,_,target=a
    y=b[0]
    for k in (x,y):
        java('seed',k,'ACCOUNT',0,'ACTIVE')
        java('payBatch',k,'BASE',10)
    java('payBatch',x,'DROP',1)
    try:
        parallel((stop,(target,)),(java,('payBatch',x,'TRANS',40)),(java,('payBatch',y,'TRANS',40)))
        log('OFFLINE retrying original payment ID DROP0 on affected key')
        java('payReplay',x,'DROP0',104)
        parallel((java,('payBatch',x,'OFF',20)),(java,('payBatch',y,'OFF',20)))
        traffic_check(a,b)
    finally:
        recover(target)
    for k in (x,y): java('payBatch',k,'AFTER',5)
    java('payVerify',x,76)
    java('payVerify',y,75)
    log('PASS PAYMENT_RETRY unique_payments=151 duplicate_debits=0 missing_acknowledged=0 net_cents=0')

def inventory():
    a,b=pick()
    x,_,target=a
    y=b[0]
    for k in (x,y): java('seed',k,'STOCK',100,'AVAILABLE')
    parallel((java,('reserve',x,0,25,12)),(java,('reserve',y,0,10,4)))
    try:
        stop(target)
        log('OFFLINE concurrency test affected=450 requests / 16 workers; control=30 requests / 6 workers')
        parallel((java,('reserve',x,25,450,16)),(java,('reserve',y,10,30,6)))
        java('reserve',x,0,10,8)
        traffic_check(a,b)
    finally:
        recover(target)
    marker = RESUME.with_suffix('.tmp')
    marker.write_text(json.dumps([x, y]))
    marker.replace(RESUME)
    finish_inventory(x, y, resume=False)

def finish_inventory(x, y, resume):
    if resume:
        # The IDs are unchanged. Already committed attempts replay their prior decision.
        java('reserve', x, 475, 25, 4)
        java('reserve', y, 40, 10, 3)
    else:
        parallel((java, ('reserve', x, 475, 25, 12)),
                 (java, ('reserve', y, 40, 10, 4)))
    java('inventoryVerify',x,500,100,100)
    java('inventoryVerify',y,50,100,50)
    log('PASS INVENTORY_RESERVATION affected=100/500 control=50/50 duplicates=0 oversold=0')

def resume_inventory():
    if not RESUME.is_file():
        raise RuntimeError('No verified post-recovery checkpoint. Start a fresh run rather than replaying the fault.')
    x, y = json.loads(RESUME.read_text())
    if x not in KEYS or y not in KEYS or x == y:
        raise RuntimeError('Checkpoint does not belong to this run.')
    log('INVENTORY POST-RECOVERY RESUME from existing request IDs')
    finish_inventory(x, y, resume=True)

def switch(ru,i):
    log('SWITCH REQUEST RU {} to Shard{}'.format(ru,i))
    output=cli('switchover ru -ru {} {} {}'.format(ru,SWITCH_TARGET,DBS[i]))
    print(output,flush=True)
    wait_for(lambda:ru_leader(ru)==i,'leader move')

def workflow():
    x=KEYS[0]
    ru,chunk=locate(x)
    original=ru_leader(ru)
    follower=next(i for i,(role,status) in ru_state(ru).items() if role=='FOLLOWER' and status=='OK')
    log('WORKFLOW baseline key={} chunk={} RU={} leader=Shard{} planned_follower=Shard{}'.format(x,chunk,ru,original,follower))
    java('seed',x,'WF',0,'RUNNING')
    java('wf',x,1,'crash',expected=75)
    log('WORKER EXIT 75 after durable commit and sink effect; queue ACK withheld')
    java('wfRead',x,1)
    java('wf',x,1,'replay')
    requested_promotion=False
    try:
        stop(follower)
        java('wf',x,2)
        java('wfRead',x,2)
        assert shard_state(follower)=='exited' and ru_leader(ru)==original
        log('CHECKPOINT 2 verified with Shard{} still offline'.format(follower))
        recover(follower)
        requested_promotion=True
        switch(ru,follower)
        assert routes(x)[x]==follower
        java('wfRead',x,2)
        java('wf',x,2,'replay')
        java('wf',x,3)
        java('wfRead',x,3)
        assert ru_leader(ru)==follower
        java('wfVerify',x)
    finally:
        if shard_state(follower)!='running': recover(follower)
        if requested_promotion and ru_leader(ru)!=original:
            wait_for(all_healthy,'healthy members before restoration')
            switch(ru,original)
        wait_for(all_healthy,'all 18 RU members after workflow')
        log('RESTORE CHECK '+summary(ru))
    log('PASS WORKFLOW_RECOVERY 3 checkpoints; 3 effects; 0 duplicate effects')

if __name__=='__main__':
    selected=sys.argv[1]
    log('ENTERPRISE GDD TEST '+selected.upper())
    try:
        wait_for(all_healthy, 'all 18 RU members in the Lab 1 baseline', 150)
        {'payment': payment, 'inventory': inventory,
         'workflow': workflow, 'resume-inventory': resume_inventory}[selected]()
    except Exception as ex:
        log('FAIL '+selected+' '+repr(ex))
        raise
