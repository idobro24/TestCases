"""Имитация Firebase: вход и Firestore REST с правилами доступа проекта."""
import json,sys,threading,datetime,re
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
DB={};LOG={'reads':0,'writes':0};L=threading.Lock();T=[datetime.datetime.now(datetime.timezone.utc)]
import os;LIM=os.environ.get('LIM')
OWNER='i.dobro24@gmail.com'
def now():
    n=max(datetime.datetime.now(datetime.timezone.utc),T[0]+datetime.timedelta(microseconds=1));T[0]=n;return n.strftime('%Y-%m-%dT%H:%M:%S.%f')+'Z'
class E(Exception):
    def __init__(s,c,st):s.c=c;s.st=st
def fld(d,k):
    v=d['fields'].get(k);return None if v is None else next(iter(v.values()))
class H(BaseHTTPRequestHandler):
    def log_message(s,*a):pass
    def out(s,c,o):
        b=json.dumps(o).encode();s.send_response(c)
        for k,v in(('Content-Type','application/json'),('Access-Control-Allow-Origin','*'),('Access-Control-Allow-Headers','*'),('Content-Length',str(len(b)))):s.send_header(k,v)
        s.end_headers();s.wfile.write(b)
    def do_OPTIONS(s):s.out(200,{})
    def do_GET(s):
        if 'reset' in s.path:DB.clear();LOG.update(reads=0,writes=0)
        s.out(200,{'db':DB,'log':LOG})
    def do_POST(s):
        b=s.rfile.read(int(s.headers.get('Content-Length',0)));p=s.path
        try:
            with L:s.out(200,s.go(p,b))
        except E as e:s.out(e.c,{'error':{'code':e.c,'message':e.st,'status':e.st}})
    def go(s,p,b):
        if 'signInWithPassword' in p:
            o=json.loads(b)
            if o['password']!='secret1':raise E(400,'INVALID_LOGIN_CREDENTIALS')
            return{'idToken':'T:'+o['email'].lower(),'refreshToken':'R:'+o['email'].lower(),'localId':'u-'+o['email'].lower(),'expiresIn':'3600'}
        if 'accounts:lookup' in p:return{'users':[{'emailVerified':True}]}
        if '/token' in p:
            from urllib.parse import parse_qs
            r=parse_qs(b.decode())['refresh_token'][0][2:];return{'id_token':'T:'+r,'refresh_token':'R:'+r,'user_id':'u-'+r,'expires_in':'3600'}
        a=s.headers.get('Authorization','')
        if not a.startswith('Bearer T:'):raise E(401,'UNAUTHENTICATED')
        me=a[9:];o=json.loads(b)
        def proj(name):return DB.get(re.match(r'(.*/projects/[^/]+)',name).group(1))
        def own(d):return me==OWNER and d and fld(d,'owner')=='u-'+me
        def inv(d):return d and me in[v['stringValue'] for v in d['fields']['members']['arrayValue'].get('values',[])]
        if p.endswith(':batchGet'):
            r=[]
            for n in o['documents']:
                d=DB.get(n);LOG['reads']+=1
                if not(own(proj(n)) or inv(proj(n))):raise E(403,'PERMISSION_DENIED')
                r.append({'found':d} if d else{'missing':n})
            return r
        if p.endswith(':runQuery'):
            par=p.split('/v1/',1)[1][:-9];q=o['structuredQuery'];col=q['from'][0]['collectionId'];r=[]
            from urllib.parse import unquote
            par=unquote(par);f=q.get('where',{}).get('fieldFilter')
            if col=='cases' and not(own(DB.get(par)) or inv(DB.get(par))):raise E(403,'PERMISSION_DENIED')
            for n,d in list(DB.items()):
                if not re.fullmatch(re.escape(par)+'/'+col+'/[^/]+',n):continue
                if f:
                    x=fld(d,f['field']['fieldPath']);v=next(iter(f['value'].values()))
                    if f['op']=='EQUAL' and x!=v:continue
                    if f['op']=='GREATER_THAN' and not(x and x>v):continue
                r.append({'document':d,'readTime':now()})
            LOG['reads']+=max(1,len(r));return r or[{'readTime':now()}]
        if p.endswith(':commit'):
            W=o['writes'];assert len(W)<=500
            if LIM and sum('/cases/' in (w.get('delete') or w['update']['name']) for w in W)>20:raise E(403,'PERMISSION_DENIED')
            t=now();new=dict(DB)
            for w in W:
                n=w.get('delete') or w['update']['name'];cur=new.get(n);c=w.get('currentDocument',{})
                if c.get('exists') is False and cur:raise E(409,'ALREADY_EXISTS')
                if 'updateTime' in c and(not cur or cur['updateTime']!=c['updateTime']):raise E(400 if cur else 404,'FAILED_PRECONDITION' if cur else 'NOT_FOUND')
                P=DB.get(re.match(r'(.*/projects/[^/]+)',n).group(1)) # как get() в правилах: состояние до пакета
                if 'delete' in w:
                    if not own(P):raise E(403,'PERMISSION_DENIED')
                    new.pop(n,None);continue
                F=w['update'].get('fields',{});m=w.get('updateMask');base=dict(cur['fields']) if cur and m else{}
                if m:
                    for k in m['fieldPaths']:
                        base.pop(k,None)
                        if k in F:base[k]=F[k]
                else:base=dict(F)
                ks={'updatedAt'}|set(m['fieldPaths'] if m else F)
                for x in w.get('updateTransforms',[]):base[x['fieldPath']]={'timestampValue':t}
                d={'name':n,'fields':base,'createTime':cur['createTime'] if cur else t,'updateTime':t}
                if '/cases/' in n:
                    if not own(P) and not(cur and inv(P) and ks<={'status','hasBug','bugText','updatedAt','updatedBy'}):raise E(403,'PERMISSION_DENIED')
                elif not own(d) or cur and not own(cur):raise E(403,'PERMISSION_DENIED')
                new[n]=d
            DB.clear();DB.update(new);LOG['writes']+=len(W);return{'commitTime':t,'writeResults':[{'updateTime':t} for _ in W]}
        raise E(404,'NOT_FOUND')
if __name__=='__main__':ThreadingHTTPServer(('0.0.0.0',int(sys.argv[1]) if len(sys.argv)>1 else 8300),H).serve_forever()
