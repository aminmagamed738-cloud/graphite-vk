package com.wdtt.client

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject

/** Delegated account authentication: end users never open a local VK WebView. */
object GraphiteServerTurn {
    private val mutex=Mutex()
    private data class Allocation(val creds:Map<String,VkTurnCreds>,val expires:Long,val calls:Int,val workers:Int)
    private var cachedLink=""
    private var cachedUntil=0L
    private var cached=emptyMap<String,VkTurnCreds>()

    private fun endpoint(link:String):Pair<String,String> {
        val uri=Uri.parse(link)
        require(uri.scheme=="https" && uri.userInfo==null && !uri.host.isNullOrBlank() &&
            uri.path?.matches(Regex("/sub/[0-9a-f]{64}"))==true){
            "Нужна личная HTTPS-подписка с серверным управлением VK. Обратитесь к администратору."
        }
        val pin=Uri.parse("https://local.invalid/?"+uri.encodedFragment.orEmpty()).getQueryParameter("pin").orEmpty()
        require(pin.startsWith("sha256/")){"В подписке нет отпечатка сервера. Запросите новую ссылку у администратора."}
        return uri.buildUpon().fragment(null).encodedQuery(null).appendPath("turn").build().toString() to pin
    }

    private fun message(code:String,status:Int):String=when(code){
        "VK_ADMIN_LOGIN_REQUIRED","VK_REAUTH_REQUIRED","VK_INTERACTIVE_AUTH_REQUIRED" -> "Администратору нужно подтвердить вход VK на сервере. На вашем устройстве вход VK не требуется."
        "VK_CALLS_NOT_ASSIGNED","VK_CALL_ENDED" -> "Администратору нужно обновить звонки в вашей подписке."
        "VK_RATE_LIMITED","VK_BROKER_BUSY" -> "Сервер временно занят. Попробуйте подключиться немного позже."
        else -> when(status){
            404 -> "Сервер ещё не поддерживает подключение без личного VK. Администратору нужно обновить управление сервером."
            410 -> "Подписка истекла или отключена. Обратитесь к администратору."
            401,403 -> "Подписка не разрешает это подключение. Обратитесь к администратору."
            else -> "Сервер не подготовил подключение. Попробуйте позже или обратитесь к администратору."
        }
    }

    private suspend fun fetch(context:Context,hash:String?=null,force:Boolean=false):Allocation {
        val link=GraphiteConfig.get(context).subscription.value
        val (url,pin)=endpoint(link)
        val form=FormBody.Builder().apply{if(hash!=null)add("hash",hash);if(force)add("refresh","1")}.build()
        val request=Request.Builder().url(url).header("Accept","application/json").post(form).build()
        return GraphiteHttps.brokerClient(pin).newCall(request).awaitGraphiteResponse().use { response ->
            val bytes=response.body.byteStream().use { stream ->
                val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                while(true){val n=stream.read(buffer);if(n<0)break;require(output.size()+n<=262144){"Слишком большой ответ сервера"};output.write(buffer,0,n)}
                output.toByteArray()
            }
            val root=runCatching{JSONObject(String(bytes,Charsets.UTF_8))}.getOrNull()
            require(response.isSuccessful){message(root?.optString("error").orEmpty(),response.code)}
            require(root?.optString("feature")=="server-vk-v1"){"Администратору нужно обновить управление VK на сервере."}
            val entries=root!!.optJSONObject("hashes")?:error("Сервер не выдал параметры подключения")
            val expiry=root.optLong("expiresAt",0)
            require(expiry in (System.currentTimeMillis()/1000+16)..(System.currentTimeMillis()/1000+600)){"Сервер выдал неверный срок действия параметров подключения"}
            val calls=root.optInt("callLimit",0);val workers=root.optInt("workersPerCall",0)
            require(calls in 1..10&&workers in 1..8){"Сервер выдал неверные параметры подписки"}
            val result=linkedMapOf<String,VkTurnCreds>()
            val keys=entries.keys()
            while(keys.hasNext()){
                val h=keys.next();require(h.matches(Regex("[A-Za-z0-9_-]{16,1024}"))){"Неверный ответ сервера"}
                require(result.size<10){"Неверное количество звонков в ответе сервера"}
                val item=entries.getJSONObject(h)
                val user=item.optString("u");val password=item.optString("p");val urls=item.optJSONArray("urls")
                require(user.isNotBlank()&&user.length<=4096&&password.isNotBlank()&&password.length<=4096&&urls!=null&&urls.length() in 1..32){"Неполные параметры подключения"}
                val addresses=(0 until urls!!.length()).map{urls.getString(it)}
                require(addresses.all{it.length<=2048&&(it.startsWith("turn:")||it.startsWith("turns:"))}){"Неверный адрес транспорта VK"}
                result[h]=VkTurnCreds(user,password,addresses)
            }
            require(result.isNotEmpty()){"Администратор ещё не подготовил подключение"}
            // Absolute TTL is bounded even if a server accidentally advertises a long one.
            Allocation(result,minOf(expiry*1000,System.currentTimeMillis()+240000),calls,workers)
        }
    }

    suspend fun prepareStart(context:Context)=withContext(Dispatchers.IO){
        mutex.withLock {
            val cfg=GraphiteConfig.get(context)
            val link=cfg.subscription.value
            require(link.isNotBlank()){"Сначала добавьте подписку"}
            val (creds,expiry,calls,workers)=fetch(context)
            require(cfg.subscription.value==link){"Подписка изменилась во время подключения. Повторите запуск."}
            cfg.saveSubscription(link,calls,workers)
            // Server-selected calls replace stale local links; the subscriber cannot create calls.
            val store=SettingsStore(context)
            store.save(store.peer.first(),creds.keys.joinToString(","),"",workers,"udp",9000)
            cachedLink=link;cached=creds;cachedUntil=expiry
        }
    }

    suspend fun credentials(context:Context,hashes:List<String>,force:Boolean=false):Map<String,VkTurnCreds> = withContext(Dispatchers.IO){
        mutex.withLock {
            val link=GraphiteConfig.get(context).subscription.value
            if(!force&&cachedLink==link&&System.currentTimeMillis()+15000<cachedUntil){
                val found=cached.filterKeys{it in hashes}
                if(found.isNotEmpty())return@withLock found
            }
            val (creds,expiry)=fetch(context,hashes.singleOrNull(),force=force)
            cachedLink=link;cached=creds;cachedUntil=expiry
            val found=creds.filterKeys{it in hashes}
            require(found.isNotEmpty()){"Администратор изменил подписку. Отключите VPN и подключитесь заново."}
            found
        }
    }
}

/** Administrator-only endpoints. Session cookies are sent only to the pinned own VPS. */
object GraphiteServerVkAdmin {
    private suspend fun request(server:ManagedServer,path:String,form:FormBody?=null):JSONObject=withContext(Dispatchers.IO){
        require(server.adminApiToken.isNotBlank()&&server.adminCertPin.isNotBlank()){"Сначала подключите защищённую админку"}
        val host=if(server.ip.contains(':'))"[${server.ip}]" else server.ip
        val request=Request.Builder().url("https://$host:56002/admin/vk/$path")
            .header("Authorization","Bearer ${server.adminApiToken}")
            .apply{if(form!=null)post(form)}.build()
        GraphiteHttps.brokerClient(server.adminCertPin).newCall(request).awaitGraphiteResponse().use{r->
            val source=r.body.source();require(source.request(262145).let{source.buffer.size<=262144}){"Слишком большой ответ сервера"}
            val body=runCatching{JSONObject(source.readUtf8())}.getOrNull()
            require(r.isSuccessful){when(r.code){
                404->"Этот сервер ещё не поддерживает серверный VK. Для WDTT с локальной админкой обновите только управление через «Проверить / другой сервер». Не переустанавливайте работающий VPN."
                409->"VK требует повторный вход или подтверждение. Завершите официальный вход и повторите сохранение."
                429->"VK ограничил частоту запросов. Подождите и повторите."
                else->"Сервер не подтвердил операцию VK: HTTP ${r.code}"
            }}
            body?:error("Неверный ответ сервера")
        }
    }
    suspend fun status(server:ManagedServer):Boolean=request(server,"status").optBoolean("configured")
    suspend fun saveSession(context:Context,server:ManagedServer){
        VkAccountSetup.enableAndLogin(context).getOrThrow()
        val form=withContext(Dispatchers.Main){
            val cm=CookieManager.getInstance()
            FormBody.Builder().add("cookies_vk_ru",cm.getCookie("https://login.vk.ru/").orEmpty())
                .add("cookies_vk_com",cm.getCookie("https://login.vk.com/").orEmpty())
                .add("user_agent",WebSettings.getDefaultUserAgent(context)).build()
        }
        request(server,"session",form)
    }
    suspend fun createCalls(server:ManagedServer,count:Int):List<String>{
        if(count<=0)return emptyList()
        val result=request(server,"calls",FormBody.Builder().add("count",count.coerceIn(1,10).toString()).build())
        val hashes=result.getJSONArray("hashes")
        return (0 until hashes.length()).map{hashes.getString(it)}
    }
}
