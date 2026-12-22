package io.github.jbbailey917.passpad

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class Item(val name: String, val size: Long, val time: Long)

/** The live connection. One per app, so it survives rotation. Main thread only. */
object Link {
    interface Screen {
        fun edited(e: Edit)
        fun filesChanged()
        fun stateChanged()
    }

    val main = Handler(Looper.getMainLooper())
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val wsHttp = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()

    var screen: Screen? = null
    var files = listOf<Item>(); private set
    var server: HttpUrl? = null; private set
    var failed = false; private set
    val pad = Pad(send = { ws?.send(it) }, show = { screen?.edited(it); saveSoon() })

    private lateinit var app: Context
    private lateinit var store: AtomicFile
    private var ws: WebSocket? = null
    private var active = false
    private var retry = 0
    private var waiting = false
    private val reconnect = Runnable { connect() }
    private val giveUp = Runnable { drop() }
    private val close = Runnable { disconnect() }
    private val writer = Runnable { save() }
    private val beat = object : Runnable {
        override fun run() { check(); main.postDelayed(this, 5000) }
    }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        store = AtomicFile(File(app.filesDir, "text.json"))
        server = prefs().getString("server", null)?.toHttpUrlOrNull()
        try { pad.load(JSONObject(String(store.readFully()))) } catch (_: Exception) {}
        app.getSystemService(ConnectivityManager::class.java)
            .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { main.post { if (active) { retry = 0; check() } } }
            })
    }

    private fun prefs() = app.getSharedPreferences("passpad", Context.MODE_PRIVATE)

    fun parse(text: String): HttpUrl? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if ("://" in t) return t.toHttpUrlOrNull()?.resolve("/")
        val hasPort = Regex(":\\d+/?$").containsMatchIn(t)
        return ("http://" + t.trimEnd('/') + if (hasPort) "" else ":8765").toHttpUrlOrNull()?.resolve("/")
    }

    fun use(url: HttpUrl) {
        server = url
        prefs().edit().putString("server", url.toString()).apply()
        files = emptyList()
        failed = false
        screen?.filesChanged()
        connect()
    }

    fun start() {
        active = true
        main.removeCallbacks(close)
        main.removeCallbacks(beat)
        retry = 0
        main.post(beat)
    }

    /** Leaving the screen: stay connected for a minute in case they come right back. */
    fun stop() {
        active = false
        main.removeCallbacks(beat)
        main.postDelayed(close, 60_000)
        save()
    }

    fun typed(text: String) {
        pad.typed(text)
        saveSoon()
    }

    fun url(name: String) = server!!.newBuilder().addPathSegment("f").addPathSegment(name).build()

    fun delete(item: Item, failed: () -> Unit) {
        http.newCall(Request.Builder().url(url(item.name)).delete().build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { main.post(failed) }
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    private fun saveSoon() {
        main.removeCallbacks(writer)
        main.postDelayed(writer, 500)
    }

    private fun save() {
        main.removeCallbacks(writer)
        val f = try { store.startWrite() } catch (_: IOException) { return }
        try {
            f.write(pad.save().toString().toByteArray())
            store.finishWrite(f)
        } catch (_: IOException) { store.failWrite(f) }
    }

    private fun check() {
        if (server == null) return
        if (!pad.ready) { if (ws == null) connect(); return }
        ws?.send("{\"ping\":1}")
        if (!waiting) { waiting = true; main.postDelayed(giveUp, 4000) }
    }

    private fun disconnect() {
        for (r in listOf(reconnect, giveUp)) main.removeCallbacks(r)
        waiting = false
        val old = ws
        ws = null
        old?.cancel()
        pad.offline()
    }

    private fun drop() {
        disconnect()
        failed = true
        screen?.stateChanged()
        if (active) main.postDelayed(reconnect, minOf(3000L, 200L shl minOf(retry++, 4)))
    }

    private fun connect() {
        disconnect()
        val url = server ?: return
        screen?.stateChanged()
        ws = wsHttp.newWebSocket(Request.Builder().url(url.resolve("/ws")!!).build(), object : WebSocketListener() {
            private fun on(ws: WebSocket, f: () -> Unit) { main.post { if (ws === this@Link.ws) f() } }
            override fun onOpen(webSocket: WebSocket, response: Response) = on(webSocket) { pad.hello() }
            override fun onMessage(webSocket: WebSocket, text: String) = on(webSocket) { receive(text) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = on(webSocket) { drop() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = on(webSocket) { drop() }
        })
    }

    private fun receive(text: String) {
        main.removeCallbacks(giveUp)
        waiting = false
        val m = JSONObject(text)
        val wasReady = pad.ready
        if (!pad.receive(m)) return connect()
        m.optJSONArray("f")?.let { files = items(it); screen?.filesChanged() }
        if (pad.ready && !wasReady) {
            retry = 0
            failed = false
            screen?.stateChanged()
        }
    }

    private fun items(a: JSONArray) = List(a.length()) {
        val f = a.getJSONArray(it)
        Item(f.getString(0), f.getLong(1), f.getLong(2))
    }
}
