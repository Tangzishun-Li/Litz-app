"""On-demand resource costs. No command, argument, path, owner or PID is transmitted."""
import hmac
import json
import math
import re
import secrets
import threading
import time
import psutil

TTL=45
WAIT=32
LIMIT=18

def label(name):
    if not isinstance(name,str) or not name.strip() or len(name)>96:
        return ""
    if not name.isprintable() or any(c in name for c in ("/","\\",":","@","?","=")):
        return ""
    return name.strip()[:38].strip()

def probe(pause=time.sleep):
    began=time.monotonic()
    before=[]
    skipped=0
    for p in psutil.process_iter():
        try:
            if p.pid==0:
                continue
            name=label(p.name())
            if not name:
                skipped+=1
                continue
            sums=p.cpu_times()
            before.append((p,name,sums.user+sums.system,time.monotonic()))
        except (psutil.Error,OSError,ValueError):
            skipped+=1
    pause(0.28)
    cores=max(1,psutil.cpu_count() or 1)
    groups={}
    for p,name,elapsed,started in before:
        try:
            sums=p.cpu_times()
            cpu=100*(sums.user+sums.system-elapsed)/max(0.001,time.monotonic()-started)/cores
            rss=max(0,int(p.memory_info().rss))
            row=groups.setdefault(name.casefold(),dict(name=name,ram=0,cpu=0,count=0))
            row["ram"]+=rss
            row["cpu"]+=max(0,cpu)
            row["count"]+=1
        except (psutil.Error,OSError,ValueError):
            skipped+=1
    rows=list(groups.values())
    for row in rows:
        row["cpu"]=round(min(100,row["cpu"]),1)
    selected=sorted(rows,key=lambda r:-r["ram"])[:11]
    for row in sorted(rows,key=lambda r:-r["cpu"])[:7]:
        if row["cpu"]>0 and row not in selected:
            selected.append(row)
    data=dict(rows=selected,skipped=skipped,total=len(rows),ms=round((time.monotonic()-began)*1000))
    while selected and len(json.dumps(data).encode())>3600:
        selected.pop()
    return data

def clean(data):
    def number(n,limit):
        if type(n) is not int or not 0<=n<=limit:
            raise ValueError()
        return n
    if not isinstance(data,dict) or set(data)!={"rows","skipped","total","ms"}:
        raise ValueError()
    rows=data["rows"]
    if not isinstance(rows,list) or len(rows)>LIMIT:
        raise ValueError()
    result=[]
    for item in rows:
        if not isinstance(item,dict) or set(item)!={"name","cpu","ram","count"}:
            raise ValueError()
        name,cpu=item["name"],item["cpu"]
        if not label(name) or label(name)!=name or type(cpu) not in (int,float) or not 0<=cpu<=100 or not math.isfinite(cpu):
            raise ValueError()
        count=number(item["count"],1000000)
        if count==0:
            raise ValueError()
        result.append(dict(name=name,cpu=round(cpu,1),ram=number(item["ram"],1<<55),count=count))
    total=number(data["total"],1000000)
    if total<len(result):
        raise ValueError()
    return dict(rows=result,skipped=number(data["skipped"],1000000),total=total,ms=number(data["ms"],300000))

class Snapshots:
    def __init__(self,clock=time.monotonic):
        self.clock=clock
        self.cache={}
        self.pending={}
        self.lock=threading.Lock()

    def _expire(self):
        now=self.clock()
        self.cache={k:v for k,v in self.cache.items() if v[0]>now}
        self.pending={k:v for k,v in self.pending.items() if v[0]>now}

    def _save(self,key,report):
        item=clean(report)
        item["at"]=int(time.time())
        self.cache[key]=(self.clock()+TTL,item)
        return dict(item,cached=False)

    def read(self,key,local=False):
        with self.lock:
            self._expire()
            if key in self.cache:
                return dict(self.cache[key][1],cached=True)
            if local:
                return self._save(key,probe())
            if key not in self.pending:
                self.pending[key]=(self.clock()+WAIT,secrets.token_hex(16))
            return {"waiting":True}

    def ticket(self,key):
        with self.lock:
            self._expire()
            return self.pending.get(key,(0,None))[1]

    def submit(self,key,job):
        with self.lock:
            self._expire()
            if key not in self.pending or not isinstance(job,dict):
                return False
            nonce=job.get("request","")
            if not isinstance(nonce,str) or not re.fullmatch("[0-9a-f]{32}",nonce) or not hmac.compare_digest(nonce,self.pending[key][1]):
                return False
            try:
                self._save(key,job.get("report"))
            except (ValueError,TypeError,OverflowError):
                return False
            self.pending.pop(key,None)
            return True
