#!/usr/bin/env python3
"""Graphite HTTPS control plane for WDTT Plus' authenticated local admin socket.
Never proxies VPN traffic. Does not edit WDTT's database or restart its service.
Subscription URLs are bearer secrets. Graphite metadata is root-only.
"""
import base64, hashlib, hmac, http.server, json, os, pathlib, secrets
import socket, socketserver, ssl, threading, time, urllib.parse, re
from graphite_vk import Broker, BrokerError

ROOT=pathlib.Path(os.environ.get('GRAPHITE_CONTROL_DIR','/etc/graphite-control'))
DB=pathlib.Path(os.environ.get('GRAPHITE_WDTT_DB','/etc/wdtt/passwords.json'))
SOCKET=os.environ.get('GRAPHITE_WDTT_SOCKET','/run/wdtt/admin.sock')
STATE_LOCK=threading.RLock()
NATIVE_LIMIT=threading.BoundedSemaphore(4)
FAILURES={}
VK_BROKER=Broker(ROOT)

class ApiError(Exception):
    def __init__(self,status,message):self.status=status;self.message=message

def read_state():
    try:return json.loads((ROOT/'subscriptions.json').read_text())
    except FileNotFoundError:return {}

def save_state(data):
    tmp=ROOT/('.state-'+secrets.token_hex(8))
    try:
        fd=os.open(str(tmp),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(fd,'w') as f:json.dump(data,f);f.flush();os.fsync(f.fileno())
        os.replace(str(tmp),str(ROOT/'subscriptions.json'))
        fd=os.open(str(ROOT),os.O_RDONLY);os.fsync(fd);os.close(fd)
    finally:
        try:tmp.unlink()
        except FileNotFoundError:pass

def native(args):
    if not NATIVE_LIMIT.acquire(timeout=2):raise ApiError(503,'Server busy; retry shortly')
    try:
        # Only the main password is loaded; it never leaves the local Unix socket.
        main=json.loads(DB.read_text()).get('main_password','')
        if not main:raise ApiError(503,'Local administrator authentication unavailable')
        with socket.socket(socket.AF_UNIX,socket.SOCK_STREAM) as s:
            s.settimeout(12);s.connect(SOCKET)
            s.sendall(json.dumps({'main_password':main,'args':args}).encode()+b'\n')
            buf=bytearray()
            while len(buf)<4*1024*1024:
                part=s.recv(32768)
                if not part:break
                buf.extend(part)
                if b'\n' in part:break
            response=json.loads(buf)
        if not response.get('ok'):raise ApiError(400,'WDTT rejected the operation; check client settings')
        return response
    except (OSError,ValueError,KeyError):raise ApiError(503,'WDTT local administration unavailable')
    finally:NATIVE_LIMIT.release()

def normalized(entry,meta):
    password=entry['password']
    if password not in meta:meta[password]={'token':secrets.token_hex(32),'calls':3,'workers':4}
    m=meta[password]
    return dict(password=password,label=entry.get('label',''),vk_hash=entry.get('vk_hash',''),ports=entry.get('ports','56000,56001,9000'),max_devices=1,
        device_ids=[entry['device_id']] if entry.get('device_id') and entry['device_id']!='-' else [],expires_at=entry.get('expires_at',0),
        is_deactivated=bool(entry.get('is_deactivated',False) or entry.get('status')=='deactivated'),
        down_bytes=entry.get('down_bytes',0),up_bytes=entry.get('up_bytes',0),active_devices=1 if entry.get('online',False) else 0,
        call_limit=m['calls'],workers_per_call=m['workers'],subscription_token=m['token'])

def all_entries():return native(['list']).get('passwords',[])
def find_entry(password):
    for e in all_entries():
        if hmac.compare_digest(e.get('password',''),password):return e
    raise ApiError(404,'Client not found')

def integer(form,key,default,maximum):
    try:n=int(form.get(key,str(default)))
    except (ValueError,TypeError):raise ApiError(400,'Invalid '+key)
    if not 1<=n<=maximum:raise ApiError(400,'Invalid '+key)
    return n

def dispatch_legacy(method,path,form=None,host=''):
    form=form or {}
    with STATE_LOCK:
        meta=read_state()
        if path.startswith('/sub/'):
            token=path[5:]
            if method!='GET' or len(token)!=64:raise ApiError(404,'Subscription not found')
            match=next(((p,m) for p,m in meta.items() if hmac.compare_digest(str(m.get('token','')),token)),None)
            if not match:raise ApiError(404,'Subscription not found')
            password,m=match;e=normalized(find_entry(password),meta)
            if e['is_deactivated'] or (e['expires_at']>0 and e['expires_at']<=time.time()):raise ApiError(410,'Subscription expired or disabled')
            # Advertise the same authenticated HTTPS host, never a request-supplied port.
            public_host=host.rsplit(':',1)[0] if ':' in host and not host.endswith(']') else host
            ports=str(e['ports']).split(',');dtls=int(ports[0]) if ports and ports[0].isdigit() else 56000
            return dict(subscriptionName=e['label'],version=1,callLimit=m['calls'],workersPerCall=m['workers'],expiresAt=e['expires_at'],profiles=[dict(name=e['label'],peer=public_host+':'+str(dtls),vkHashes=','.join(e['vk_hash'].split(',')[:m['calls']]),workersPerHash=m['workers'],listenPort=9000,password=password)])
        if method=='GET' and path=='/admin/info':return dict(feature='graphite-subscription-v1',version='1.1.0',mode='wdtt-local-bridge',workerBudgetEnforced=False,maxDevices=1)
        if method=='GET' and path=='/admin/passwords':
            result=[normalized(e,meta) for e in all_entries()];save_state(meta);return {'passwords':result}
        if method!='POST':raise ApiError(405,'Method not allowed')
        if path in ('/admin/passwords','/admin/passwords/update'):
            password=form.get('password','')
            old=find_entry(password) if path.endswith('/update') else None
            prior=meta.get(password,{'calls':3,'workers':4})
            calls=integer(form,'call_limit',prior['calls'],10);workers=integer(form,'workers_per_call',prior['workers'],8)
            if integer(form,'max_devices',1,10)!=1:raise ApiError(400,'This WDTT version binds one device per access')
            label=form.get('label',old.get('label','') if old else '')[:80]
            hashes=form.get('vk_hash',old.get('vk_hash','') if old else '')
            if not hashes.strip() or len(hashes)>16000:raise ApiError(400,'VK call links are required')
            if old:
                result=native(['update-client','--password',password,'--label',label,'--vk-hash',hashes,'--ports',old.get('ports','56000,56001,9000')])
            else:
                days=integer(form,'days',30,365)
                result=native(['create','--days',str(days),'--label',label,'--vk-hash',hashes])
                password=result['password']['password']
            m=meta.setdefault(password,{'token':secrets.token_hex(32)})
            m.update(calls=calls,workers=workers);save_state(meta)
            return normalized(result.get('password') or find_entry(password),meta)
        suffix=path.removeprefix('/admin/passwords/')
        if suffix in ('activate','deactivate','delete','unbind-device'):
            password=form.get('password','');find_entry(password)
            command='unbind' if suffix=='unbind-device' else suffix
            result=native([command,'--password',password])
            if command=='delete':meta.pop(password,None);save_state(meta);return {'ok':True}
            return normalized(result.get('password') or find_entry(password),meta)
        raise ApiError(404,'Not found')

def subscription_snapshot(token):
    if not re.fullmatch(r'[0-9a-f]{64}',token):raise ApiError(404,'Subscription not found')
    with STATE_LOCK:
        meta=read_state()
        match=next(((p,m) for p,m in meta.items() if hmac.compare_digest(str(m.get('token','')),token)),None)
        if not match:raise ApiError(404,'Subscription not found')
        password,m=match;e=normalized(find_entry(password),meta)
        if e['is_deactivated'] or (e['expires_at']>0 and e['expires_at']<=time.time()):raise ApiError(410,'Subscription expired or disabled')
        hashes=[]
        for raw in e['vk_hash'].split(','):
            h=raw.strip()
            if h.startswith('https://'):
                url=urllib.parse.urlsplit(h)
                if url.hostname not in ('vk.com','vk.ru','m.vk.com','m.vk.ru'):continue
                h=url.path.split('/call/join/',1)[-1].strip('/')
            if re.fullmatch(r'[A-Za-z0-9_-]{16,1024}',h) and h not in hashes:hashes.append(h)
        return password,hashes[:m['calls']],m['calls'],m['workers']

def dispatch(method,path,form=None,host=''):
    form=form or {}
    try:
        if path=='/admin/vk/status' and method=='GET':return VK_BROKER.status()
        if path=='/admin/vk/session' and method=='POST':return VK_BROKER.save_session(form)
        if path=='/admin/vk/logout' and method=='POST':return VK_BROKER.forget_session()
        if path=='/admin/vk/calls' and method=='POST':return VK_BROKER.create_calls(integer(form,'count',1,10))
        if path.startswith('/sub/') and path.endswith('/turn'):
            if method!='POST':raise ApiError(405,'Method not allowed')
            token=path[5:-5];password,hashes,calls,workers=subscription_snapshot(token)
            requested=form.get('hash','')
            if requested:
                if requested not in hashes:raise ApiError(403,'VK_CALL_NOT_ASSIGNED')
                hashes=[requested]
            credentials=VK_BROKER.credentials(hashes,force=True) if form.get('refresh')=='1' else VK_BROKER.credentials(hashes)
            # Recheck revocation and assignment after outbound network calls.
            password2,current,_,_=subscription_snapshot(token)
            if password2!=password:raise ApiError(410,'Subscription changed')
            credentials={h:c for h,c in credentials.items() if h in current}
            if not credentials:raise ApiError(409,'VK_CALLS_NOT_ASSIGNED')
            return dict(version=1,feature='server-vk-v1',callLimit=calls,workersPerCall=workers,
                expiresAt=min(c['expiresAt'] for c in credentials.values()),hashes=credentials)
        result=dispatch_legacy(method,path,form,host)
        if method=='GET' and path.startswith('/sub/'):
            result.update(turnBroker='server-vk-v1',vkManagedBy='server')
        if method=='GET' and path=='/admin/info':result.update(serverVk=True,version='1.2.0')
        return result
    except BrokerError as e:raise ApiError(e.status,e.code)

class Handler(http.server.BaseHTTPRequestHandler):
    server_version='Graphite';sys_version='';protocol_version='HTTP/1.0'
    def log_message(self,*args):pass # Tokens, URLs, headers and passwords never enter logs.
    def setup(self):self.request.settimeout(15);super().setup()
    def answer(self,status,data):
        payload=json.dumps(data,separators=(',',':')).encode()
        self.send_response(status);self.send_header('Content-Type','application/json; charset=utf-8')
        self.send_header('Cache-Control','no-store, private');self.send_header('Referrer-Policy','no-referrer')
        self.send_header('X-Content-Type-Options','nosniff');self.send_header('Content-Length',str(len(payload)))
        self.send_header('Connection','close');self.end_headers();self.wfile.write(payload)
    def execute(self):
        try:
            if len(self.path)>8192:raise ApiError(414,'URL too long')
            path=urllib.parse.urlsplit(self.path).path
            if not path.startswith('/sub/'):
                ip=self.client_address[0];now=time.monotonic()
                with STATE_LOCK:
                    failed=[t for t in FAILURES.get(ip,[]) if now-t<60]
                    if len(failed)>=8:raise ApiError(429,'Retry later')
                    expected='Bearer '+(ROOT/'admin.token').read_text().strip()
                    if not hmac.compare_digest(self.headers.get('Authorization',''),expected):
                        if len(FAILURES)>2048:FAILURES.clear()
                        FAILURES[ip]=failed+[now];raise ApiError(401,'Unauthorized')
            size=int(self.headers.get('Content-Length','0'))
            if size<0 or size>65536:raise ApiError(413,'Request too large')
            form={k:v[-1] for k,v in urllib.parse.parse_qs(self.rfile.read(size).decode(),max_num_fields=32).items()} if size else {}
            result=dispatch(self.command,path,form,self.headers.get('Host',''))
            self.answer(200,result)
        except ApiError as e:self.answer(e.status,{'error':e.message})
        except (OSError,ValueError,KeyError,TypeError):self.answer(500,{'error':'Operation unavailable; no credentials were returned'})
    do_GET=execute;do_POST=execute

class Server(socketserver.ThreadingMixIn,http.server.HTTPServer):
    daemon_threads=True;request_queue_size=16
    slots=threading.BoundedSemaphore(24)
    def process_request(self,request,address):
        if not self.slots.acquire(blocking=False):self.shutdown_request(request);return
        try:super().process_request(request,address)
        except BaseException:self.slots.release();raise
    def process_request_thread(self,request,address):
        try:super().process_request_thread(request,address)
        finally:self.slots.release()
    def handle_error(self,*args):pass

def main():
    os.umask(0o077)
    server=Server(('0.0.0.0',int(os.environ.get('GRAPHITE_PORT','56002'))),Handler)
    tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.minimum_version=ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(str(ROOT/'admin.crt'),str(ROOT/'admin.key'))
    server.socket=tls.wrap_socket(server.socket,server_side=True,do_handshake_on_connect=False)
    server.serve_forever(poll_interval=.5)
if __name__=='__main__':main()
