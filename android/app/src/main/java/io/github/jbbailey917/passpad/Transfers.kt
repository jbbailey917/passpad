package io.github.jbbailey917.passpad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors

/** One upload or download. [item] is set for downloads, [source] for uploads. */
class Transfer(val name: String, val item: Item?, val source: Uri?) {
    @Volatile var percent = 0
    @Volatile var error: String? = null
    @Volatile var cancelled = false
    @Volatile var call: Call? = null
    fun cancel() { cancelled = true; call?.cancel() }
}

object Transfers {
    val list = mutableListOf<Transfer>() // main thread only
    val waiting = ArrayDeque<Transfer>() // main thread only
    var changed: (() -> Unit)? = null    // set while the screen is showing

    fun upload(c: Context, uris: List<Uri>) = add(c, uris.map { Transfer(nameOf(c, it), null, it) }, uris)
    fun download(c: Context, item: Item) = add(c, listOf(Transfer(item.name, item, null)), emptyList())

    private fun add(c: Context, new: List<Transfer>, uris: List<Uri>) {
        if (new.isEmpty()) return
        list += new
        waiting += new
        changed?.invoke()
        val intent = Intent(c, TransferService::class.java)
        if (uris.isNotEmpty()) { // hand the service our permission to read these files
            intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        c.startForegroundService(intent)
    }

    fun remove(t: Transfer) {
        t.cancel()
        waiting -= t
        list -= t
        changed?.invoke()
    }

    private fun nameOf(c: Context, uri: Uri): String {
        val name = try {
            c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) { null }
        return name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    // Where each shared file was saved, so tapping it again opens it.
    private fun saved(c: Context) = c.getSharedPreferences("saved", Context.MODE_PRIVATE)
    private fun key(i: Item) = "${i.size}/${i.time}/${i.name}"
    fun remember(c: Context, i: Item, uri: Uri) = saved(c).edit().putString(key(i), uri.toString()).apply()
    fun isSaved(c: Context, i: Item) = saved(c).contains(key(i))
    fun savedUri(c: Context, i: Item): Uri? {
        val uri = Uri.parse(saved(c).getString(key(i), null) ?: return null)
        val there = try { c.contentResolver.openFileDescriptor(uri, "r")?.close(); true } catch (_: Exception) { false }
        if (!there) saved(c).edit().remove(key(i)).apply()
        return uri.takeIf { there }
    }

    fun mime(name: String) = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    fun view(uri: Uri, name: String): Intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(name))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Keeps transfers going when you leave the app. */
class TransferService : Service() {
    private val pool = Executors.newFixedThreadPool(2)
    private val running = mutableListOf<Transfer>()
    private val notes by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        Link.init(this)
        notes.createNotificationChannel(NotificationChannel("progress", getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW))
        notes.createNotificationChannel(NotificationChannel("done", getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, progressNote(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        while (Transfers.waiting.isNotEmpty()) {
            val t = Transfers.waiting.removeFirst()
            running += t
            pool.execute {
                if (!t.cancelled) try {
                    if (t.source != null) upload(t, t.source) else download(t, t.item!!)
                } catch (e: Exception) {
                    Log.w("Passpad", "Transfer failed", e)
                    if (!t.cancelled) t.error = (e as? Refused)?.message ?: getString(R.string.failed)
                }
                Link.main.post { finished(t) }
            }
        }
        if (running.isEmpty()) stopSelf()
        return START_NOT_STICKY
    }

    private class Refused(message: String) : IOException(message)

    private fun finished(t: Transfer) {
        running -= t
        if (t.error == null) Transfers.list -= t
        Transfers.changed?.invoke()
        if (Transfers.changed == null && !t.cancelled) doneNote(t)
        if (running.isEmpty()) stopSelf() else notes.notify(1, progressNote())
    }

    override fun onTimeout(startId: Int, fgsType: Int) { // Android's 6-hour daily limit
        running.forEach { it.error = getString(R.string.failed); it.call?.cancel() }
        stopSelf()
    }

    override fun onDestroy() { pool.shutdown() }

    private fun open() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun progressNote(): Notification {
        val t = running.firstOrNull() ?: Transfers.waiting.firstOrNull()
        val more = running.size + Transfers.waiting.size - 1
        return Notification.Builder(this, "progress").setSmallIcon(R.drawable.ic_note)
            .setContentTitle(t?.name ?: getString(R.string.app_name))
            .setContentText(if (more > 0) getString(R.string.and_more, more) else null)
            .setProgress(100, t?.percent ?: 0, t == null || t.percent == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open()).build()
    }

    private fun doneNote(t: Transfer) {
        val uri = t.item?.takeIf { t.error == null }?.let { Transfers.savedUri(this, it) }
        val tap = if (uri == null) open() else PendingIntent.getActivity(this, t.hashCode(), Transfers.view(uri, t.name), PendingIntent.FLAG_IMMUTABLE)
        val text = t.error ?: getString(if (t.item != null) R.string.saved_to else R.string.sent)
        notes.notify(t.name, 2, Notification.Builder(this, "done").setSmallIcon(R.drawable.ic_note)
            .setContentTitle(t.name).setContentText(text).setAutoCancel(true).setContentIntent(tap).build())
    }

    private fun copy(t: Transfer, from: InputStream, to: OutputStream, total: Long) {
        val buf = ByteArray(128 * 1024)
        var done = 0L
        while (true) {
            val n = from.read(buf)
            if (n < 0) break
            if (t.cancelled) throw IOException()
            to.write(buf, 0, n)
            done += n
            val p = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
            if (p != t.percent) {
                t.percent = p
                Link.main.post {
                    Transfers.changed?.invoke()
                    if (t === running.firstOrNull() && p % 5 == 0) notes.notify(1, progressNote())
                }
            }
        }
    }

    private fun upload(t: Transfer, uri: Uri) {
        // The server needs the exact size first. Some apps don't know it, so copy those files here.
        var size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        var temp: File? = null
        try {
            if (size <= 0) {
                temp = File.createTempFile("upload", null, cacheDir)
                contentResolver.openInputStream(uri)!!.use { i -> temp.outputStream().use { copy(t, i, it, 0) } }
                size = temp.length()
            }
            val body = object : RequestBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = size
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    (temp?.inputStream() ?: contentResolver.openInputStream(uri)!!).use { copy(t, it, sink.outputStream(), size) }
                }
            }
            val call = Link.http.newCall(Request.Builder().url(Link.url(t.name)).put(body).build())
            t.call = call
            call.execute().use {
                if (it.code == 507) throw Refused(getString(R.string.disk_full))
                if (!it.isSuccessful) throw IOException()
            }
        } finally { temp?.delete() }
    }

    private fun download(t: Transfer, item: Item) {
        val call = Link.http.newCall(Request.Builder().url(Link.url(item.name)).header("Accept-Encoding", "identity").build())
        t.call = call
        call.execute().use { r ->
            if (!r.isSuccessful) throw IOException()
            val body = r.body!!
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
                put(MediaStore.MediaColumns.MIME_TYPE, Transfers.mime(item.name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Passpad")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: throw IOException()
            try {
                contentResolver.openOutputStream(uri)!!.use { copy(t, body.byteStream(), it, body.contentLength()) }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            Transfers.remember(this, item, uri)
        }
    }
}
