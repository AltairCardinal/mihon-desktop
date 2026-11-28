package mihon.desktop.network

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One local neutral page, shared by native host fixtures. Observations never claim an input was delivered. */
internal class SourceBrowserInputFixture(holdPageResponse: Boolean = false) : AutoCloseable {
    val closeRequested = CompletableDeferred<Unit>()
    private val provider = AtomicReference<(() -> String?)?>()
    private val last = AtomicReference(JsonObject(emptyMap()))
    private val total = AtomicInteger()
    private val kinds = ConcurrentHashMap<String, AtomicInteger>()
    private val timingStart = AtomicLong(System.nanoTime())
    private val firstObservedMicros = ConcurrentHashMap<String, Long>()
    private val releasePage = if (holdPageResponse) CountDownLatch(1) else null
    private val pageRequested = AtomicBoolean()
    private val workers = releasePage?.let { Executors.newFixedThreadPool(2) }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String get() = "http://127.0.0.1:${server.address.port}/"
    val closeUrl: String get() = "${url}close"
    val metadataUrl: String get() = "${url}metadata"
    val eventsUrl: String get() = "${url}events"
    val releaseUrl: String get() = "${url}release"
    val pageReady: Boolean get() = (kinds["ready"]?.get() ?: 0) > 0
    val pageWaitingForRelease: Boolean get() = pageRequested.get() && releasePage?.count == 1L
    var metadataProvider: (() -> String?)?
        get() = provider.get()
        set(value) {
            provider.set(value)
        }

    init {
        server.createContext("/metadata") { exchange ->
            if (exchange.requestMethod != "GET") {
                exchange.reply(405)
            } else {
                val metadata = provider.get()?.invoke()
                if (metadata == null) exchange.reply(503) else exchange.reply(200, metadata, "application/json")
            }
        }
        server.createContext("/events") { exchange ->
            when (exchange.requestMethod) {
                "GET" -> exchange.reply(200, observations(), "application/json")
                "POST" -> receiveObservation(exchange)
                else -> exchange.reply(405)
            }
        }
        server.createContext("/close") { exchange ->
            if (exchange.requestMethod == "POST") {
                closeRequested.complete(Unit)
                exchange.reply(200)
            } else {
                exchange.reply(405)
            }
        }
        if (releasePage != null) {
            server.executor = workers
            server.createContext("/release") { exchange ->
                if (exchange.requestMethod != "POST") {
                    exchange.reply(405)
                } else {
                    val released = synchronized(releasePage) {
                        pageWaitingForRelease.also { if (it) releasePage.countDown() }
                    }
                    exchange.reply(if (released) 204 else 409)
                }
            }
        }
        server.createContext("/") { exchange ->
            when {
                releasePage == null -> exchange.reply(200, PAGE, "text/html")
                exchange.requestURI.path != "/" || exchange.requestMethod != "GET" -> exchange.reply(404)
                releasePage.count == 0L -> exchange.reply(200, PAGE, "text/html")
                pageRequested.compareAndSet(false, true) && releasePage.await(30, TimeUnit.SECONDS) ->
                    exchange.reply(200, PAGE, "text/html")
                else -> exchange.reply(503)
            }
        }
        server.start()
    }

    fun markWindowOpenRequested() {
        check(total.get() == 0)
        timingStart.set(System.nanoTime())
    }

    private fun receiveObservation(exchange: HttpExchange) {
        val observedMicros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - timingStart.get())
        val bytes = exchange.requestBody.use { it.readNBytes(4097) }
        if (bytes.size > 4096) {
            exchange.reply(413)
            return
        }
        val data = try {
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
        val kind = (data?.get("kind") as? JsonPrimitive)?.contentOrNull
        if (data == null || kind !in KINDS) {
            exchange.reply(400)
            return
        }
        kinds.computeIfAbsent(checkNotNull(kind)) { AtomicInteger() }.incrementAndGet()
        val trustedFocusedInput = (data["trusted"] as? JsonPrimitive)?.booleanOrNull == true &&
            (data["documentFocused"] as? JsonPrimitive)?.booleanOrNull == true &&
            (data["activeId"] as? JsonPrimitive)?.contentOrNull == "words" &&
            (data["activeTag"] as? JsonPrimitive)?.contentOrNull == "INPUT"
        if (kind == "ready" || (kind == "focusin" || kind == "input") && trustedFocusedInput) {
            firstObservedMicros.merge(kind, observedMicros, ::minOf)
        }
        total.incrementAndGet()
        last.set(data)
        exchange.reply(204)
    }

    fun observations(): String = buildJsonObject {
        put("accepted", total.get())
        put("kinds", buildJsonObject { kinds.toSortedMap().forEach { (name, count) -> put(name, count.get()) } })
        put("last", last.get())
        put("firstObservedMicros", buildJsonObject {
            firstObservedMicros.toSortedMap().forEach { (name, micros) -> put(name, micros) }
        })
    }.toString()

    override fun close() {
        provider.set(null)
        server.stop(0)
        workers?.shutdownNow()
    }

    private fun HttpExchange.reply(status: Int, text: String? = null, type: String = "text/plain") {
        if (text == null) {
            sendResponseHeaders(status, -1)
            close()
        } else {
            val bytes = text.toByteArray(Charsets.UTF_8)
            responseHeaders.add("Content-Type", "$type; charset=utf-8")
            sendResponseHeaders(status, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }
    }

    private companion object {
        val KINDS = setOf(
            "ready", "focusin", "focusout", "keydown", "keyup", "beforeinput", "input",
            "compositionstart", "compositionupdate", "compositionend",
            "window-focus", "window-blur", "record", "popup-open", "popup-close",
        )
        val PAGE = """
            <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>SB-01 中性输入夹具</title>
            <style>body{font:18px sans-serif;max-width:760px;margin:32px;color:#203040;background:#f8fafc}input,button{font:inherit;padding:10px;margin:6px 0}input{width:90%}button{display:block}output{display:block;min-height:30px;background:white;padding:8px}:focus-visible{outline:3px solid #126acf}</style>
            <h1>SB-01 原生输入夹具</h1><p>仅本地中性输入，不涉及账号或登录。</p>
            <label for="words">中文输入</label><input id="words" placeholder="请键入：你好，世界" autocomplete="off">
            <button id="record">记录当前文字</button><output id="result">尚未记录</output>
            <button id="popup">打开本地测试弹窗</button><p id="scale"></p>
            <button id="close">返回应用并关闭夹具</button>
            <output id="focus-trace">尚未收到网页事件</output>
            <script>
            const counts={keydown:0,input:0,focusin:0};
            function observe(kind,event){
              const active=document.activeElement;
              if(Object.hasOwn(counts,kind)) counts[kind]++;
              const state={kind,activeId:active?.id||'',activeTag:active?.tagName||'',documentFocused:document.hasFocus(),trusted:event?.isTrusted===true,key:event?.key||'',inputType:event?.inputType||''};
              document.querySelector('#focus-trace').textContent='网页焦点：'+state.activeTag+'#'+state.activeId+'；网页已聚焦：'+state.documentFocused+'；按键：'+counts.keydown+'；输入：'+counts.input+'；事件：'+kind;
              fetch('/events',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(state)}).catch(()=>{});
            }
            ['focusin','focusout','keydown','keyup','beforeinput','input','compositionstart','compositionupdate','compositionend'].forEach(kind=>document.addEventListener(kind,event=>observe(kind,event),true));
            window.addEventListener('focus',event=>observe('window-focus',event));
            window.addEventListener('blur',event=>observe('window-blur',event));
            document.querySelector('#record').onclick=()=>{document.querySelector('#result').textContent=document.querySelector('#words').value;observe('record')};
            document.querySelector('#popup').onclick=()=>{observe('popup-open');alert('SB01 本地测试弹窗');observe('popup-close')};
            document.querySelector('#close').onclick=()=>fetch('/close',{method:'POST'});
            function scale(){document.querySelector('#scale').textContent='devicePixelRatio='+devicePixelRatio+' / width='+innerWidth}
            window.onresize=scale;scale();observe('ready');
            </script></html>
        """.trimIndent()
    }
}
