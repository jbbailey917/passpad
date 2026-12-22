package io.github.jbbailey917.passpad

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Runs the app's code against the real passpad.py. Needs python3. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PadTest {
    private val port = 8791
    private val base = "http://127.0.0.1:$port"
    private val http = OkHttpClient()
    private lateinit var data: File
    private lateinit var server: Process

    private fun boot() {
        server = ProcessBuilder("python3", File("../../passpad.py").canonicalPath, "--host", "127.0.0.1", "--port", "$port", "--data", data.path)
            .redirectErrorStream(true).redirectOutput(File(data, "log")).start()
        repeat(50) {
            try { http.newCall(Request.Builder().url(base).build()).execute().close(); return } catch (_: Exception) { Thread.sleep(100) }
        }
        error("server didn't start: " + File(data, "log").readText())
    }

    @Before fun up() { data = createTempDir(); boot() }
    @After fun down() { server.destroy(); server.waitFor(); data.deleteRecursively() }

    /** A device driven by the test, with an editor that must always match its Pad. */
    private inner class Device {
        val inbox = LinkedBlockingQueue<Pair<WebSocket, String?>>()
        var ws: WebSocket? = null
        var shown = ""
        var pad = Pad({ ws?.send(it) }, { shown = it.apply(shown) })
        fun connect() {
            ws?.cancel()
            pad.offline()
            ws = http.newWebSocket(Request.Builder().url("$base/ws").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { inbox.put(webSocket to null) }
                override fun onMessage(webSocket: WebSocket, text: String) { inbox.put(webSocket to text) }
            })
        }
        fun pump(ms: Long = 0) {
            while (true) {
                val (w, m) = inbox.poll(ms, TimeUnit.MILLISECONDS) ?: return
                if (w !== ws) continue
                if (m == null) pad.hello() else if (!pad.receive(JSONObject(m))) connect()
                assertEquals(shown, pad.local)
            }
        }
        fun type(s: String) { shown = s; pad.typed(s) }
        fun restart() { // as if Android killed the app
            val state = pad.save().toString()
            pad = Pad({ ws?.send(it) }, { shown = it.apply(shown) }).apply { load(JSONObject(state)) }
            connect()
        }
    }

    @Test fun edits_from_both_sides_always_converge() {
        val r = Random(7)
        val a = Device()
        val b = Device()
        listOf(a, b).forEach { it.connect(); it.pump(300) }
        repeat(1500) {
            val d = if (r.nextBoolean()) a else b
            val s = d.shown
            val p = r.nextInt(s.length + 1)
            val n = if (r.nextInt(5) < 2) minOf(r.nextInt(6), s.length - p) else 0
            d.type(s.substring(0, p) + listOf("x", "yy", "😀", "\n", "").random(r) + s.substring(p + n))
            if (r.nextInt(60) == 0) d.connect()
            d.pump(r.nextLong(3))
        }
        repeat(3) { a.pump(300); b.pump(300) }
        assertEquals(a.shown, b.shown)
        assertTrue(a.shown.length > 200)
        assertTrue(!a.pad.unsent && !b.pad.unsent)
        Thread.sleep(500)
        assertEquals(File(data, "text.txt").readText().length, a.shown.toByteArray().toString(Charsets.UTF_8).length)
    }

    @Test fun offline_typing_survives_app_and_server_restarts() {
        val a = Device()
        val b = Device()
        listOf(a, b).forEach { it.connect(); it.pump(300) }
        a.type("base 😀")
        a.pump(200); b.pump(200)
        a.ws!!.cancel(); a.pad.offline()
        a.type("base 😃 phone")      // shares half an emoji with what was there
        b.type("pc base 😀"); b.pump(200)
        a.restart(); a.pump(400); b.pump(300)
        assertEquals("pc base 😃 phone", a.shown)
        assertEquals(a.shown, b.shown)
        a.restart(); a.pump(400)
        assertEquals("pc base 😃 phone", a.shown)
        Thread.sleep(400)
        server.destroy(); server.waitFor(); boot()
        a.type(a.shown + "!")
        a.connect(); b.connect(); a.pump(400); b.pump(400); a.pump(300)
        assertEquals("pc base 😃 phone!", a.shown)
        assertEquals(a.shown, b.shown)
    }

    private fun settle(ms: Long = 600) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
    }

    private fun shot(a: Activity, name: String) {
        val v = a.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File("build/shots").mkdirs()
        File("build/shots/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun the_app_itself() {
        fun put(name: String, size: Int) =
            http.newCall(Request.Builder().url("$base/f/$name").put(ByteArray(size).toRequestBody(null as okhttp3.MediaType?)).build()).execute().close()
        put("Trip photo.jpg", 2_400_000); put("quarterly report with a rather long file name 2026.pdf", 840_000)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = c.get()
        val dialog = ShadowAlertDialog.getLatestDialog() as android.app.AlertDialog
        dialog.findViewById<EditText>(R.id.address).setText("127.0.0.1:$port")
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        settle()
        assertEquals("Live on 127.0.0.1", app.findViewById<TextView>(R.id.state).text.toString())
        assertEquals(2, app.findViewById<ListView>(R.id.files).adapter.count)

        val pc = Device().apply { connect(); pump(300) }
        val box = app.findViewById<EditText>(R.id.text)
        box.append("Hello from my phone")
        settle(100); pc.pump(200)
        assertEquals("Hello from my phone", pc.shown)
        box.setSelection(5)
        pc.type("PC: " + pc.shown); settle(200)
        assertEquals("PC: Hello from my phone", box.text.toString())
        assertEquals(9, box.selectionStart)            // cursor stayed after "Hello"
        box.text.insert(0, "a\r\nb"); pc.pump(200)
        assertEquals("a\nbPC: Hello from my phone", pc.shown)

        app.findViewById<View>(R.id.clear).performClick(); pc.pump(200)
        assertEquals("", pc.shown)
        app.findViewById<View>(R.id.clear).performClick(); pc.pump(200)
        assertEquals("a\nbPC: Hello from my phone", pc.shown)

        c.newIntent(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.com"))
        pc.pump(200)
        assertTrue(pc.shown.endsWith("phone\nhttps://example.com"))
        shot(app, "phone")

        c.stop()                                        // away, then back
        pc.type("changed while away"); settle(200)
        c.start(); settle(200)
        assertEquals("changed while away", box.text.toString())
    }

    /** Stands in for both another app's files and Android's Downloads. */
    class Files : ContentProvider() {
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(names[u.toString()])) }
        override fun getType(u: Uri): String? = null
        override fun insert(u: Uri, v: ContentValues?) = Uri.parse("$u/${stored.size + 1}").also { stored[it.toString()] = File.createTempFile("saved", null) }
        override fun delete(u: Uri, s: String?, a: Array<String>?) = if (stored.remove(u.toString()) != null) 1 else 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 1
        override fun openFile(u: Uri, mode: String): ParcelFileDescriptor =
            if (u.lastPathSegment == "stream") { // like a cloud app: no size known up front
                val (from, to) = ParcelFileDescriptor.createPipe()
                ParcelFileDescriptor.AutoCloseOutputStream(to).use { it.write(stored["$u"]!!.readBytes()) } // a file underneath, so this can't block
                from
            } else ParcelFileDescriptor.open(stored[u.toString()] ?: throw java.io.FileNotFoundException(), ParcelFileDescriptor.parseMode(mode))
        companion object { val stored = mutableMapOf<String, File>(); val names = mutableMapOf<String, String>() }
    }

    private fun runService() {
        val s = Robolectric.buildService(TransferService::class.java, Intent()).create().startCommand(0, 1)
        settle(2000)
        s.destroy()
    }

    @Test fun files_go_both_ways() {
        for (a in listOf("other.app", "media")) Robolectric.buildContentProvider(Files::class.java).create(a)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = c.get()
        Link.use(Link.parse("127.0.0.1:$port")!!)
        settle()
        val bytes = Random(1).nextBytes(5_000_000)
        val uris = listOf("holiday & 100% ünï #1.jpg", "holiday & 100% ünï #1.jpg").mapIndexed { i, n ->
            Uri.parse("content://other.app/$i").also {
                Files.stored["$it"] = File.createTempFile("src", null).apply { writeBytes(bytes) }
                Files.names["$it"] = n
            }
        }
        c.newIntent(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)))
        assertEquals(2, Transfers.list.size)
        runService()
        assertEquals(0, Transfers.list.size)
        assertEquals(setOf("holiday & 100% ünï #1.jpg", "holiday & 100% ünï #1 (2).jpg"), Link.files.map { it.name }.toSet())
        for (f in Link.files) http.newCall(Request.Builder().url(Link.url(f.name)).build()).execute().use {
            assertTrue(it.body!!.bytes().contentEquals(bytes))
        }

        val item = Link.files[0]
        Transfers.download(app, item)
        runService()
        val saved = Transfers.savedUri(app, item)!!
        assertTrue(Files.stored["$saved"]!!.readBytes().contentEquals(bytes))

        val gone = Link.files[1]                         // a failed download leaves nothing behind
        http.newCall(Request.Builder().url(Link.url(gone.name)).delete().build()).execute().close()
        Transfers.download(app, gone)
        val before = Files.stored.size
        runService()
        assertEquals(before, Files.stored.size)
        assertTrue(Transfers.list.single().error != null)
        Transfers.remove(Transfers.list.single())

        val cloud = Uri.parse("content://other.app/stream")
        Files.stored["$cloud"] = File.createTempFile("src", null).apply { writeBytes(bytes.copyOf(300_000)) }
        Files.names["$cloud"] = "cloud.bin"
        Transfers.upload(app, listOf(cloud))
        runService()
        val up = Link.files.single { it.name == "cloud.bin" }
        assertEquals(300_000, up.size)
        Link.delete(up) {}

        var failed = false
        Link.delete(item) { failed = true }
        settle(2500)
        assertTrue(!failed && Link.files.isEmpty())
    }

    @Test @Config(qualifiers = "+night") fun dark() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        Link.use(Link.parse("127.0.0.1:$port")!!)
        settle()
        shot(c.get(), "dark")
    }

    @Test fun addresses() {
        assertEquals("http://traveler:8765/", Link.parse(" traveler ").toString())
        assertEquals("http://100.64.0.5:9000/", Link.parse("100.64.0.5:9000/").toString())
        assertEquals("https://box.tail1.ts.net/", Link.parse("https://box.tail1.ts.net").toString())
        assertEquals(null, Link.parse("not an address"))
    }
}
