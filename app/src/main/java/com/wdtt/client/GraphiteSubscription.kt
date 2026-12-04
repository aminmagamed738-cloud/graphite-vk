package com.wdtt.client

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class GraphiteConfig private constructor(context: Context) {
    private val prefs=context.applicationContext.getSharedPreferences("graphite-mode",Context.MODE_PRIVATE)
    private val secure=SecureStringStore(context.applicationContext)
    val role=MutableStateFlow(prefs.getString("role","")?:"")
    val calls=MutableStateFlow(prefs.getInt("calls",3).coerceIn(1,10))
    val workers=MutableStateFlow(prefs.getInt("workers",4).coerceIn(1,8))
    val subscription=MutableStateFlow(secure.decrypt(prefs.getString("subscription",null))?:"")
    fun setRole(value:String) {require(value in listOf("","user","admin"));prefs.edit().putString("role",value).apply();role.value=value}
    fun saveSubscription(url:String,callLimit:Int,workerLimit:Int) {
        calls.value=callLimit.coerceIn(1,10);workers.value=workerLimit.coerceIn(1,8);subscription.value=url
        prefs.edit().putString("subscription",secure.encrypt(url)).putInt("calls",calls.value).putInt("workers",workers.value).apply()
    }
    fun sshPin(host:String,port:Int)=prefs.getString("ssh:$host:$port",null)
    fun trustSsh(host:String,port:Int,pin:String) {prefs.edit().putString("ssh:$host:$port",pin).apply()}
    companion object {
        @Volatile private var instance:GraphiteConfig?=null
        fun get(context:Context):GraphiteConfig=instance?:synchronized(this){instance?:GraphiteConfig(context).also{instance=it}}
    }
}

object GraphiteHttps {
    private val clients=object:LinkedHashMap<String,OkHttpClient>(8,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,OkHttpClient>?):Boolean=size>8
    }
    @Synchronized
    fun client(pin:String?):OkHttpClient {
        val key=pin.orEmpty()
        return clients.getOrPut(key){buildClient(pin)}
    }
    @Synchronized
    fun brokerClient(pin:String):OkHttpClient=clients.getOrPut("broker:"+pin){
        buildClient(pin).newBuilder().readTimeout(120,TimeUnit.SECONDS).callTimeout(150,TimeUnit.SECONDS).build()
    }
    private fun buildClient(pin:String?):OkHttpClient {
        val builder=OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS)
            .callTimeout(35,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        if(!pin.isNullOrBlank()) {
            require(pin.startsWith("sha256/")){"Неверный отпечаток сертификата"}
            val expected=android.util.Base64.decode(pin.removePrefix("sha256/"),android.util.Base64.DEFAULT)
            require(expected.size==32){"Неверный отпечаток сертификата"}
            val trust=object:X509TrustManager {
                override fun checkClientTrusted(chain:Array<out X509Certificate>?,authType:String?) {throw CertificateException("Client certificate not supported")}
                override fun checkServerTrusted(chain:Array<out X509Certificate>?,authType:String?) {
                    val cert=chain?.firstOrNull()?:throw CertificateException("Missing certificate")
                    cert.checkValidity()
                    if(!MessageDigest.isEqual(expected,MessageDigest.getInstance("SHA-256").digest(cert.encoded)))throw CertificateException("Certificate fingerprint changed")
                }
                override fun getAcceptedIssuers():Array<X509Certificate> = emptyArray()
            }
            val tls=SSLContext.getInstance("TLS").apply{init(null,arrayOf(trust),null)}
            builder.sslSocketFactory(tls.socketFactory,trust).hostnameVerifier{_,_->true}
        }
        return builder.build()
    }
}

object GraphiteSubscriptions {
    suspend fun import(context:Context,link:String):Result<Int> = withContext(Dispatchers.IO) {
        try {
            val raw=link.trim();require(raw.length in 1..8192){"Проверьте ссылку подписки"}
            var uri=Uri.parse(raw)
            if(uri.scheme=="graphite")uri=Uri.parse(uri.getQueryParameter("url")?:error("В ссылке нет адреса подписки"))
            val store=SettingsStore(context)
            require(!TunnelManager.running.value&&!TunnelManager.isConnecting.value){"Сначала отключите VPN"}
            val body=if(uri.scheme=="qwdtt")raw else {
                require(uri.scheme=="https"&&!uri.host.isNullOrBlank()&&uri.userInfo==null){"Нужна защищённая HTTPS-ссылка подписки"}
                val fragment=uri.encodedFragment.orEmpty()
                val pin=Uri.parse("https://local.invalid/?$fragment").getQueryParameter("pin")
                val clean=uri.buildUpon().fragment(null).build().toString()
                GraphiteHttps.client(pin).newCall(Request.Builder().url(clean).header("Accept","application/json").build()).awaitGraphiteResponse().use {response->
                    require(response.isSuccessful){if(response.code==410)"Подписка истекла или отключена" else "Подписка недоступна: HTTP ${response.code}"}
                    val source=response.body.byteStream();val buffer=ByteArray(8192);val output=ByteArrayOutputStream()
                    while(true){val n=source.read(buffer);if(n<0)break;require(output.size()+n<=262144){"Подписка слишком большая"};output.write(buffer,0,n)}
                    val bytes=output.toByteArray()
                    require(bytes.size<=262144){"Подписка слишком большая"};String(bytes,Charsets.UTF_8)
                }
            }
            val parsed=SubscriptionImport.parsePayload(body)?:error("Формат подписки не распознан")
            val profile=parsed.profiles.firstOrNull()?:error("В подписке нет серверов")
            require(profile.password.isNotBlank()){ "В подписке нет ключа доступа" }
            val root=runCatching{JSONObject(body)}.getOrNull()
            val calls=(root?.optInt("callLimit",3)?:3).coerceIn(1,10)
            val workers=(root?.optInt("workersPerCall",profile.workersPerHash)?:profile.workersPerHash).coerceIn(1,8)
            val hashes=profile.vkHashes.split(',').map{it.trim()}.filter{it.isNotBlank()}.distinct().take(calls).joinToString(",")
            store.save(profile.peer,hashes,"",workers,"udp",9000)
            store.saveConnectionPassword(profile.password);store.saveVkAccountWorkersPerHash(workers)
            store.saveVkAuthMode("account");store.saveTurnHosts("");store.saveManualPortsEnabled(false)
            store.saveConnectionMode(SettingsStore.CONNECTION_MODE_VPN)
            GraphiteConfig.get(context).saveSubscription(raw,calls,workers)
            Result.success(calls)
        } catch(e:CancellationException){throw e}
        catch(e:Exception){Result.failure(IllegalArgumentException(e.message?:"Не удалось импортировать подписку"))}
    }
}

object GraphiteCallPool {
    private val mutex=Mutex()
    suspend fun ensure(context:Context,forceRenew:Boolean=false):Result<Int> = mutex.withLock {
        val cfg=GraphiteConfig.get(context);val store=SettingsStore(context)
        val desired=cfg.calls.value
        val dead=TunnelManager.endedVkHashes.value.toSet()
        val saved=store.vkHashes.first()
        val old=retainedGraphiteCalls(saved,dead,desired)
        val fresh=if(forceRenew)emptyList() else old
        val needed=(desired-fresh.size).coerceAtLeast(0)
        // Persist trimming even when no new calls are needed; otherwise dead or
        // excess calls survive forever and are passed back to the tunnel.
        if(needed==0){
            val retained=fresh.joinToString(",")
            if(saved!=retained)store.save(store.peer.first(),retained,"",cfg.workers.value,"udp",9000)
            return@withLock Result.success(fresh.size)
        }
        val result=VkCallHashGenerator.generateHashes(context,needed)
        return@withLock result.map {generated->
            val all=(fresh+generated).distinct().take(desired)
            require(all.isNotEmpty()){ "VK не создал звонки" }
            store.save(store.peer.first(),all.joinToString(","),"",cfg.workers.value,"udp",9000)
            store.saveVkAccountWorkersPerHash(cfg.workers.value)
            TunnelManager.endedVkHashes.value=emptyList()
            all.size
        }
    }
}
