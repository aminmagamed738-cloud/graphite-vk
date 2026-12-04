import importlib.util,json,os,pathlib,sys,tempfile,time,unittest
from unittest.mock import patch
ASSETS=pathlib.Path(__file__).resolve().parents[1]/'app/src/main/assets'
sys.path.insert(0,str(ASSETS))
from graphite_vk import Broker,BrokerError
import graphite_gateway as gateway

HASH='a'*32
TOKEN='b'*64
ACCOUNT='private-vk-account-token'
COOKIE='remixsid=private-session-cookie'

class BrokerTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.b=Broker(self.temp.name);self.requests=[]
        self.b._post=self.fake_post
    def tearDown(self):self.temp.cleanup()
    def fake_post(self,url,form,session,cookie=None):
        self.requests.append((url,form,cookie))
        if 'act=web_token' in url:
            self.assertEqual(COOKIE,cookie);return {'data':{'access_token':ACCOUNT}}
        self.assertIsNone(cookie,'Account cookie leaked outside login domain')
        if 'messages.getCallToken' in url:
            self.assertEqual(ACCOUNT,form['access_token']);return {'response':{'token':'private-call-token','api_base_url':'https://calls.okcdn.ru/'}}
        if form.get('method')=='auth.anonymLogin':
            self.assertEqual('private-call-token',json.loads(form['session_data'])['auth_token']);return {'session_key':'private-ok-key'}
        if form.get('method')=='vchat.joinConversationByLink':
            self.assertEqual(HASH,form['joinLink']);return {'turn_server':{'username':'temporary-user','credential':'temporary-pass','urls':['turn:relay.example:3478?transport=udp']}}
        if 'calls.start' in url:return {'response':{'join_link':'https://vk.com/call/join/'+HASH,'call_id':'123'}}
        raise AssertionError('Unexpected outbound request')
    def save(self):return self.b.save_session({'cookies_vk_ru':COOKIE,'user_agent':'Graphite test'})
    def test_no_session_never_falls_back_to_anonymous(self):
        with self.assertRaises(BrokerError) as caught:self.b.credentials([HASH])
        self.assertEqual('VK_ADMIN_LOGIN_REQUIRED',caught.exception.code);self.assertEqual([],self.requests)
    def test_save_validates_and_persists_private_session(self):
        self.assertTrue(self.save()['configured'])
        path=pathlib.Path(self.temp.name)/'vk-session.json'
        self.assertEqual(0o600,path.stat().st_mode&0o777)
        restarted=Broker(self.temp.name);restarted._post=self.fake_post
        result=restarted.credentials([HASH]);self.assertIn(HASH,result)
        public=json.dumps(result)
        for secret in [ACCOUNT,COOKIE,'private-call-token','private-ok-key']:self.assertNotIn(secret,public)
    def test_short_lived_credentials_are_cached(self):
        self.save();first=self.b.credentials([HASH]);count=len(self.requests)
        self.assertEqual(first,self.b.credentials([HASH]));self.assertEqual(count,len(self.requests))
        self.assertLessEqual(first[HASH]['expiresAt'],int(time.time())+240)
    def test_logout_clears_session_and_credential_cache(self):
        self.save();self.b.credentials([HASH]);self.b.forget_session()
        self.assertFalse(self.b.status()['configured']);self.assertEqual({},self.b.cache)
        with self.assertRaises(BrokerError):self.b.credentials([HASH])
    def test_logout_during_join_discards_inflight_credentials(self):
        self.save()
        def joined(h):self.b.forget_session();return dict(u='u',p='p',urls=['turn:x:3478'],expiresAt=int(time.time())+240)
        self.b._join=joined
        with self.assertRaises(BrokerError) as caught:self.b.credentials([HASH])
        self.assertEqual('VK_SESSION_CHANGED',caught.exception.code)
    def test_failed_login_does_not_replace_previous_session(self):
        self.save();before=(pathlib.Path(self.temp.name)/'vk-session.json').read_bytes()
        self.b._mint_token=lambda s:(_ for _ in ()).throw(BrokerError(409,'VK_REAUTH_REQUIRED'))
        with self.assertRaises(BrokerError):self.save()
        self.assertEqual(before,(pathlib.Path(self.temp.name)/'vk-session.json').read_bytes())
    def test_session_rejects_header_injection(self):
        with self.assertRaises(BrokerError):self.b.save_session({'cookies_vk_ru':COOKIE+'\r\nX: y','user_agent':'Test'})
        self.assertFalse(self.b.status()['configured'])
    def test_untrusted_ok_endpoint_rejected(self):
        for url in ['http://calls.okcdn.ru/','https://okcdn.ru.evil.test/','https://u:p@calls.okcdn.ru/','https://calls.okcdn.ru:8443/','https://calls.okcdn.ru/?token=x']:
            with self.subTest(url=url),self.assertRaises(BrokerError):self.b._ok_endpoint(url)
    def test_cookie_cannot_be_forwarded_to_cdn(self):
        real=Broker(self.temp.name)
        with self.assertRaises(BrokerError) as caught:real._post('https://calls.okcdn.ru/fb.do',{},dict(ua='test'),cookie=COOKIE)
        self.assertEqual('VK_UNTRUSTED_ENDPOINT',caught.exception.code)
    def test_errors_do_not_echo_credentials(self):
        with self.assertRaises(BrokerError) as caught:self.b._api_error({'error':{'error_code':14,'error_msg':COOKIE+ACCOUNT}})
        self.assertEqual('VK_INTERACTIVE_AUTH_REQUIRED',str(caught.exception))
    def test_created_calls_are_persisted_immediately(self):
        self.save();self.assertEqual([HASH],self.b.create_calls(1)['hashes'])
        data=json.loads((pathlib.Path(self.temp.name)/'vk-owned-calls.json').read_text());self.assertEqual(HASH,data[0]['hash'])

class GatewayTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.root=pathlib.Path(self.temp.name)
        self.meta={'private-access':dict(token=TOKEN,calls=2,workers=4)}
        self.entry=dict(password='private-access',vk_hash=HASH,label='Test',expires_at=int(time.time())+1000)
        self.patches=[patch.object(gateway,'ROOT',self.root),patch.object(gateway,'read_state',lambda:self.meta),patch.object(gateway,'find_entry',lambda p:self.entry),patch.object(gateway,'VK_BROKER')]
        for p in self.patches:p.start()
        gateway.VK_BROKER.credentials.return_value={HASH:dict(u='u',p='p',urls=['turn:x:3478'],expiresAt=int(time.time())+240)}
    def tearDown(self):
        for p in reversed(self.patches):p.stop()
        self.temp.cleanup()
    def test_personal_subscription_returns_only_assigned_calls(self):
        result=gateway.dispatch('POST','/sub/'+TOKEN+'/turn')
        self.assertEqual([HASH],list(result['hashes']));self.assertNotIn('private-access',json.dumps(result))
    def test_bad_token_is_rejected_before_calling_vk(self):
        with self.assertRaises(gateway.ApiError):gateway.dispatch('POST','/sub/'+'f'*64+'/turn')
        gateway.VK_BROKER.credentials.assert_not_called()
    def test_unassigned_call_is_rejected(self):
        with self.assertRaises(gateway.ApiError) as caught:gateway.dispatch('POST','/sub/'+TOKEN+'/turn',{'hash':'x'*32})
        self.assertEqual(403,caught.exception.status);gateway.VK_BROKER.credentials.assert_not_called()
    def test_expired_subscription_is_rejected(self):
        self.entry['expires_at']=1
        with self.assertRaises(gateway.ApiError) as caught:gateway.dispatch('POST','/sub/'+TOKEN+'/turn')
        self.assertEqual(410,caught.exception.status);gateway.VK_BROKER.credentials.assert_not_called()
    def test_revocation_during_join_is_rechecked(self):
        def revoked(h):self.entry['is_deactivated']=True;return {HASH:dict(u='u',p='p',urls=['turn:x'],expiresAt=int(time.time())+240)}
        gateway.VK_BROKER.credentials.side_effect=revoked
        with self.assertRaises(gateway.ApiError) as caught:gateway.dispatch('POST','/sub/'+TOKEN+'/turn')
        self.assertEqual(410,caught.exception.status)
    def test_removed_assignment_is_not_returned(self):
        def changed(h):self.entry['vk_hash']='z'*32;return {HASH:dict(u='u',p='p',urls=['turn:x'],expiresAt=int(time.time())+240)}
        gateway.VK_BROKER.credentials.side_effect=changed
        with self.assertRaises(gateway.ApiError):gateway.dispatch('POST','/sub/'+TOKEN+'/turn')
    def test_turn_endpoint_is_post_only(self):
        with self.assertRaises(gateway.ApiError) as caught:gateway.dispatch('GET','/sub/'+TOKEN+'/turn')
        self.assertEqual(405,caught.exception.status)

if __name__=='__main__':unittest.main(verbosity=2)
