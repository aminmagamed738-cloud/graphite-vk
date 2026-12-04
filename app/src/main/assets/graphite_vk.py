"""Authenticated VK credential broker. Account cookies never enter subscriptions.
Uses the same account-authenticated call flow as the Android client; no anonymous
VK-token fallback, captcha bypass or alternative VPN transport is provided.
"""
import concurrent.futures, json, os, pathlib, secrets, threading, time
import urllib.error, urllib.parse, urllib.request, uuid

class BrokerError(Exception):
    def __init__(self,status,code):self.status=status;self.code=code;super().__init__(code)

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None

class Broker:
    def __init__(self,root):
        self.root=pathlib.Path(root)
        self.lock=threading.RLock();self.cache_lock=threading.RLock()
        self.join_gate=threading.BoundedSemaphore(3)
        self.batch_gate=threading.BoundedSemaphore(2);self.create_gate=threading.BoundedSemaphore(1)
        self.opener=urllib.request.build_opener(NoRedirect())
        self.token_value=None;self.token_until=0;self.last_error=None
        self.cache={};self.last_create=0;self.generation=0

    def _read(self,name):
        try:return json.loads((self.root/name).read_text())
        except FileNotFoundError:return None
        except (OSError,ValueError):raise BrokerError(503,'VK_SESSION_STORAGE_UNAVAILABLE')

    def _write(self,name,data):
        self.root.mkdir(mode=0o700,parents=True,exist_ok=True)
        temp=self.root/('.vk-'+secrets.token_hex(12))
        try:
            fd=os.open(str(temp),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
            with os.fdopen(fd,'w') as f:json.dump(data,f);f.flush();os.fsync(f.fileno())
            os.replace(temp,self.root/name)
            fd=os.open(str(self.root),os.O_RDONLY)
            try:os.fsync(fd)
            finally:os.close(fd)
        finally:
            try:temp.unlink()
            except FileNotFoundError:pass

    def status(self):
        with self.lock:
            configured=self._read('vk-session.json') is not None
            return dict(feature='server-vk-v1',configured=configured,
                authenticated=configured and self.token_value is not None and time.monotonic()<self.token_until,
                needsReauth=bool(self.last_error=='VK_REAUTH_REQUIRED'))

    @staticmethod
    def _header(value,maximum):
        if not isinstance(value,str) or len(value)>maximum or any(ord(c)<32 or ord(c)>126 for c in value):
            raise BrokerError(400,'INVALID_VK_SESSION')
        return value

    def save_session(self,form):
        session={'cookies':{},'ua':self._header(form.get('user_agent',''),1024),'savedAt':int(time.time())}
        if not session['ua']:raise BrokerError(400,'INVALID_VK_SESSION')
        for domain,key in [('vk.ru','cookies_vk_ru'),('vk.com','cookies_vk_com')]:
            cookie=self._header(form.get(key,''),24576)
            if cookie:session['cookies'][domain]=cookie
        if not session['cookies']:raise BrokerError(400,'INVALID_VK_SESSION')
        # Validate before replacing a previously working session.
        token=self._mint_token(session)
        with self.lock:
            self._write('vk-session.json',session)
            self.token_value=token;self.token_until=time.monotonic()+15*60;self.last_error=None;self.generation+=1
            with self.cache_lock:self.cache.clear()
        return self.status()

    def forget_session(self):
        with self.lock:
            try:(self.root/'vk-session.json').unlink()
            except FileNotFoundError:pass
            self.token_value=None;self.token_until=0;self.last_error=None;self.generation+=1
            with self.cache_lock:self.cache.clear()
        return self.status()

    def _post(self,url,form,session,cookie=None):
        parsed=urllib.parse.urlsplit(url);host=(parsed.hostname or '').lower()
        allowed=host in ('login.vk.ru','login.vk.com','api.vk.ru') or host=='ok.ru' or host.endswith(('.ok.ru','.okcdn.ru'))
        if parsed.scheme!='https' or parsed.username or parsed.password or parsed.port not in (None,443) or not allowed:
            raise BrokerError(502,'VK_UNTRUSTED_ENDPOINT')
        headers={'Content-Type':'application/x-www-form-urlencoded','User-Agent':session['ua'],'Origin':'https://vk.ru','Referer':'https://vk.ru/'}
        if cookie:
            # Session cookies must never be forwarded to an API/CDN or other domain.
            if host not in ('login.vk.ru','login.vk.com'):raise BrokerError(502,'VK_UNTRUSTED_ENDPOINT')
            headers['Cookie']=cookie
        try:
            req=urllib.request.Request(url,data=urllib.parse.urlencode(form).encode(),headers=headers,method='POST')
            with self.opener.open(req,timeout=10) as response:
                raw=response.read(262145)
                if len(raw)>262144:raise BrokerError(502,'VK_RESPONSE_TOO_LARGE')
                result=json.loads(raw)
                if not isinstance(result,dict):raise BrokerError(502,'VK_INVALID_RESPONSE')
                return result
        except BrokerError:raise
        except (OSError,ValueError,urllib.error.URLError):raise BrokerError(502,'VK_NETWORK_UNAVAILABLE')

    def _mint_token(self,session):
        network_error=None
        for domain,cookie in session['cookies'].items():
            if domain not in ('vk.ru','vk.com'):raise BrokerError(400,'INVALID_VK_SESSION')
            try:
                result=self._post('https://login.'+domain+'/?act=web_token',
                    {'version':'1','app_id':'6287487','access_token':''},session,cookie)
            except BrokerError as e:network_error=e;continue
            data=result.get('data')
            token=data.get('access_token') if isinstance(data,dict) else None
            if isinstance(token,str) and token:return token
        if network_error:raise network_error
        raise BrokerError(409,'VK_REAUTH_REQUIRED')

    def _session_token(self):
        with self.lock:
            session=self._read('vk-session.json')
            if session is None:raise BrokerError(409,'VK_ADMIN_LOGIN_REQUIRED')
            if self.token_value is None or time.monotonic()>=self.token_until:
                try:self.token_value=self._mint_token(session)
                except BrokerError as e:self.last_error=e.code;raise
                self.token_until=time.monotonic()+15*60;self.last_error=None
            return session,self.token_value

    @staticmethod
    def _api_error(result):
        error=result.get('error')
        if isinstance(error,dict):
            code=error.get('error_code')
            if code==5:raise BrokerError(409,'VK_REAUTH_REQUIRED')
            if code in (6,9,10,29):raise BrokerError(429,'VK_RATE_LIMITED')
            if code==14:raise BrokerError(409,'VK_INTERACTIVE_AUTH_REQUIRED')
            if code in (951,954) or isinstance(code,int) and 9000<=code<=9999:raise BrokerError(410,'VK_CALL_ENDED')
            raise BrokerError(502,'VK_API_REJECTED')
        if 'error_code' in result:raise BrokerError(502,'VK_CALL_API_REJECTED')

    def _vk(self,method,form):
        for attempt in range(2):
            session,token=self._session_token()
            result=self._post('https://api.vk.ru/method/'+method+'?v=5.275',dict(form,access_token=token),session)
            try:self._api_error(result)
            except BrokerError as e:
                if e.code=='VK_REAUTH_REQUIRED':
                    with self.lock:
                        if self.token_value==token:self.token_value=None;self.token_until=0
                        self.last_error=e.code
                    if attempt==0:continue
                raise
            return session,result.get('response')
        raise BrokerError(409,'VK_REAUTH_REQUIRED')

    @staticmethod
    def _ok_endpoint(base):
        if not base:base='https://calls.okcdn.ru/'
        p=urllib.parse.urlsplit(base);host=(p.hostname or '').lower()
        if p.scheme!='https' or p.username or p.password or p.port not in (None,443) or not (host=='ok.ru' or host.endswith(('.ok.ru','.okcdn.ru'))) or p.query or p.fragment:
            raise BrokerError(502,'VK_UNTRUSTED_ENDPOINT')
        return base.rstrip('/')+'/fb.do'

    def _join(self,hashed):
        if not self.join_gate.acquire(timeout=1):raise BrokerError(503,'VK_BROKER_BUSY')
        try:
            session,response=self._vk('messages.getCallToken',{})
            if not isinstance(response,dict) or not response.get('token'):raise BrokerError(502,'VK_INVALID_RESPONSE')
            endpoint=self._ok_endpoint(response.get('api_base_url',''))
            device=str(uuid.uuid5(uuid.NAMESPACE_URL,'graphite-server-vk:'+hashed))
            login=self._post(endpoint,{'session_data':json.dumps(dict(version=3,device_id=device,client_version=1.1,client_type='SDK_JS',auth_token=response['token'])),
                'method':'auth.anonymLogin','format':'JSON','application_key':'CGMMEJLGDIHBABABA'},session)
            self._api_error(login)
            if not login.get('session_key'):raise BrokerError(502,'VK_INVALID_RESPONSE')
            joined=self._post(endpoint,dict(joinLink=hashed,isVideo='false',protocolVersion='5',capabilities='2F7F',
                method='vchat.joinConversationByLink',format='JSON',application_key='CGMMEJLGDIHBABABA',session_key=login['session_key']),session)
            self._api_error(joined);turn=joined.get('turn_server',{})
            if not isinstance(turn,dict):raise BrokerError(502,'VK_INVALID_RESPONSE')
            user=turn.get('username');password=turn.get('credential') or turn.get('password');urls=turn.get('urls') or [turn.get('url')]
            if isinstance(urls,str):urls=[urls]
            if not isinstance(urls,list):raise BrokerError(502,'VK_INVALID_RESPONSE')
            urls=[u for u in urls if isinstance(u,str) and len(u)<=2048 and u.startswith(('turn:','turns:'))][:32]
            if not isinstance(user,str) or not 1<=len(user)<=4096 or not isinstance(password,str) or not 1<=len(password)<=4096 or not urls:raise BrokerError(502,'VK_INVALID_RESPONSE')
            return dict(u=user,p=password,urls=urls,expiresAt=int(time.time())+240)
        finally:self.join_gate.release()

    def credentials(self,hashes,force=False):
        hashes=list(dict.fromkeys(hashes))[:10]
        if not hashes:raise BrokerError(409,'VK_CALLS_NOT_ASSIGNED')
        if not self.batch_gate.acquire(blocking=False):raise BrokerError(503,'VK_BROKER_BUSY')
        try:
            with self.lock:
                self._session_token();generation=self.generation
            out={};missing=[];now=time.time()
            with self.cache_lock:
                self.cache={h:c for h,c in self.cache.items() if c['expiresAt']>now+30}
                for h in hashes:
                    if force and h in self.cache and self.cache[h]['expiresAt']<now+230:self.cache.pop(h,None)
                    if h in self.cache:out[h]=dict(self.cache[h])
                    else:missing.append(h)
            errors=[]
            with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
                futures={pool.submit(self._join,h):h for h in missing}
                for future in concurrent.futures.as_completed(futures):
                    h=futures[future]
                    try:out[h]=future.result()
                    except BrokerError as e:errors.append(e)
            with self.lock:
                if self.generation!=generation:raise BrokerError(409,'VK_SESSION_CHANGED')
                with self.cache_lock:
                    for h,c in out.items():
                        if len(self.cache)>=128 and h not in self.cache:self.cache.pop(next(iter(self.cache)))
                        self.cache[h]=dict(c)
            if not out:raise (errors[0] if errors else BrokerError(502,'VK_CREDENTIALS_UNAVAILABLE'))
            return out
        finally:self.batch_gate.release()

    def create_calls(self,count):
        if not isinstance(count,int) or not 1<=count<=10:raise BrokerError(400,'INVALID_CALL_COUNT')
        # Separate from the session mutex: sleeps must not stall status and subscribers.
        if not self.create_gate.acquire(blocking=False):raise BrokerError(503,'VK_BROKER_BUSY')
        try:
            with self.lock:
                self._session_token();generation=self.generation
            owned=self._read('vk-owned-calls.json') or []
            if len(owned)+count>200:raise BrokerError(409,'VK_CALL_CLEANUP_REQUIRED')
            hashes=[]
            for _ in range(count):
                delay=3-(time.monotonic()-self.last_create)
                if delay>0:time.sleep(delay)
                with self.lock:
                    if self.generation!=generation:raise BrokerError(409,'VK_SESSION_CHANGED')
                _,response=self._vk('calls.start',{})
                self.last_create=time.monotonic()
                link=response.get('join_link','') if isinstance(response,dict) else ''
                p=urllib.parse.urlsplit(link)
                if p.scheme!='https' or p.hostname not in ('vk.com','vk.ru','m.vk.com','m.vk.ru') or '/call/join/' not in p.path:raise BrokerError(502,'VK_INVALID_RESPONSE')
                h=p.path.split('/call/join/',1)[1].strip('/')
                if not 16<=len(h)<=1024 or any(c not in 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-' for c in h):raise BrokerError(502,'VK_INVALID_RESPONSE')
                owned.append(dict(hash=h,createdAt=int(time.time()),callId=response.get('call_id')))
                self._write('vk-owned-calls.json',owned);hashes.append(h)
            return {'hashes':hashes}
        finally:self.create_gate.release()
