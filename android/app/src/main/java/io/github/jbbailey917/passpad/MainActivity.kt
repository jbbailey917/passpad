package io.github.jbbailey917.passpad

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), Link.Screen {
    private lateinit var text: PadEditText
    private lateinit var state: TextView
    private lateinit var clear: TextView
    private lateinit var copy: TextView
    private lateinit var list: ListView
    private var applying = false
    private var cleared: String? = null
    private var dialog: AlertDialog? = null
    private val endUndo = Runnable { cleared = null; clear.setText(R.string.clear) }
    private val endCopied = Runnable { copy.setText(R.string.copy) }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        Link.init(this)
        setContentView(R.layout.main)
        text = findViewById(R.id.text)
        state = findViewById(R.id.state)
        clear = findViewById(R.id.clear)
        copy = findViewById(R.id.copy)
        list = findViewById(R.id.files)
        findViewById<View>(R.id.bottom).clipToOutline = true
        insets(findViewById(R.id.root))

        text.isSaveEnabled = false // the text lives in Link.pad
        text.setText(Link.pad.local)
        text.setSelection(text.length())
        text.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) { if (!applying) Link.typed(s.toString()) }
            override fun afterTextChanged(s: Editable) {}
        })
        copy.setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Passpad", text.text.toString()))
            copy.setText(R.string.copied)
            copy.removeCallbacks(endCopied)
            copy.postDelayed(endCopied, 1200)
        }
        clear.setOnClickListener {
            clear.removeCallbacks(endUndo)
            val undo = cleared
            if (undo != null) {
                endUndo.run()
                text.text.insert(0, undo)
            } else if (text.length() > 0) {
                cleared = text.text.toString()
                text.text.clear()
                clear.setText(R.string.undo)
                clear.postDelayed(endUndo, 6000)
            }
        }
        findViewById<View>(R.id.add).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK)
        }
        findViewById<View>(R.id.server).setOnClickListener { askServer() }
        list.adapter = rows
        list.emptyView = findViewById(R.id.empty)
        list.setOnItemClickListener { _, _, i, _ -> (rows.getItem(i) as? Item)?.let(::openOrDownload) }

        if (saved == null) shared(intent)
        if (Link.server == null) askServer()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shared(intent)
    }

    override fun onStart() {
        super.onStart()
        Link.screen = this
        Transfers.changed = rows::notifyDataSetChanged
        if (text.text.toString() != Link.pad.local) { // changed while we weren't looking
            applying = true
            text.setText(Link.pad.local)
            text.setSelection(text.length())
            applying = false
        }
        rows.notifyDataSetChanged()
        stateChanged()
        Link.start()
    }

    override fun onStop() {
        super.onStop()
        if (Link.screen === this) {
            Link.screen = null
            Transfers.changed = null
            Link.stop()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    // ---- from the live connection ----
    override fun edited(e: Edit) {
        applying = true
        text.splice(e)
        applying = false
    }

    override fun filesChanged() = rows.notifyDataSetChanged()

    override fun stateChanged() {
        val host = Link.server?.host
        state.text = when {
            host == null -> getString(R.string.no_server)
            Link.pad.ready -> getString(R.string.live, host)
            Link.failed -> getString(R.string.offline, host)
            else -> getString(R.string.connecting, host)
        }
        val color = if (Link.pad.ready) R.color.go else if (Link.failed) R.color.bad else R.color.dim
        state.compoundDrawablesRelative[0]?.mutate()?.setTint(getColor(color))
    }

    // ---- files ----
    private fun shared(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(@Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> return
        }.filter { it.scheme == "content" }
        if (uris.isNotEmpty()) return send(uris)
        val t = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return
        val now = text.text
        text.text.append(if (now.isEmpty() || now.endsWith("\n")) t else "\n$t")
        text.setSelection(text.length())
    }

    private fun send(uris: List<Uri>) {
        if (Link.server == null) return Toast.makeText(this, R.string.need_server, Toast.LENGTH_LONG).show()
        askNotifications()
        Transfers.upload(this, uris)
    }

    private fun openOrDownload(item: Item) {
        val uri = Transfers.savedUri(this, item)
        if (uri == null) {
            if (Transfers.list.any { it.item == item && it.error == null }) return
            Transfers.list.removeAll { it.item == item }
            askNotifications()
            return Transfers.download(this, item)
        }
        try { startActivity(Transfers.view(uri, item.name)) }
        catch (_: ActivityNotFoundException) { Toast.makeText(this, R.string.no_app, Toast.LENGTH_LONG).show() }
    }

    private fun askNotifications() {
        val asked = getPreferences(MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && !asked.getBoolean("asked", false)) {
            asked.edit().putBoolean("asked", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    @Deprecated("The replacement needs the androidx library")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request != PICK || result != RESULT_OK || data == null) return
        val many = data.clipData
        send(if (many != null) List(many.itemCount) { many.getItemAt(it).uri } else listOfNotNull(data.data))
    }

    private fun remove(item: Item) {
        dialog = AlertDialog.Builder(this).setMessage(getString(R.string.delete_ask, item.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                Link.delete(item) { Toast.makeText(applicationContext, R.string.failed, Toast.LENGTH_SHORT).show() }
            }.show()
    }

    private val rows = object : BaseAdapter() {
        // Uploads (and failed downloads) first; a running download shows on its file's own row.
        private fun top() = Transfers.list.filter { t -> t.item == null || t.item !in Link.files }
        override fun getCount() = top().size + Link.files.size
        override fun getItem(i: Int): Any = top().let { if (i < it.size) it[i] else Link.files[i - it.size] }
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val v = old ?: layoutInflater.inflate(R.layout.row, parent, false)
            val row = getItem(i)
            val item = row as? Item
            val t = row as? Transfer ?: Transfers.list.find { it.item == item }
            val name = item?.name ?: t!!.name
            v.findViewById<TextView>(R.id.name).text = name
            v.findViewById<TextView>(R.id.info).apply {
                text = when {
                    t?.error != null -> t.error
                    t != null -> "${t.percent}%"
                    Transfers.isSaved(context, item!!) -> getString(R.string.saved_size, Formatter.formatShortFileSize(context, item.size))
                    else -> Formatter.formatShortFileSize(context, item.size)
                }
                setTextColor(getColor(if (t?.error != null) R.color.bad else R.color.dim))
            }
            v.findViewById<ProgressBar>(R.id.progress).apply {
                visibility = if (t != null && t.error == null) View.VISIBLE else View.GONE
                progress = t?.percent ?: 0
            }
            v.findViewById<ImageButton>(R.id.remove).apply {
                contentDescription = getString(if (t != null) R.string.cancel_name else R.string.delete_name, name)
                setOnClickListener { if (t != null) Transfers.remove(t) else remove(item!!) }
            }
            return v
        }
    }

    // ---- setup ----
    private fun askServer() {
        if (dialog?.isShowing == true) return
        val field = EditText(this).apply {
            id = R.id.address
            hint = getString(R.string.server_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(Link.server?.toString()?.removePrefix("http://")?.trimEnd('/') ?: "")
            setSelection(length())
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(field) }
        val d = AlertDialog.Builder(this).setTitle(R.string.server_title).setMessage(R.string.server_help).setView(box)
            .setPositiveButton(R.string.connect, null)
            .apply { if (Link.server != null) setNegativeButton(android.R.string.cancel, null) else setCancelable(false) }
            .create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog = d
        d.show()
        fun save() {
            val url = Link.parse(field.text.toString())
            if (url == null) field.error = getString(R.string.server_bad) else { Link.use(url); d.dismiss() }
        }
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
        field.setOnEditorActionListener { _, _, _ -> save(); true }
        field.requestFocus()
    }

    /** Draw behind the system bars, stay above the keyboard, and hide the files while typing. */
    private fun insets(root: View) {
        if (Build.VERSION.SDK_INT < 30) return // the system does the padding there
        window.setDecorFitsSystemWindows(false)
        val gap = resources.getDimensionPixelSize(R.dimen.gap)
        root.setOnApplyWindowInsetsListener { v, w ->
            val i = w.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(i.left + gap, i.top, i.right + gap, i.bottom + gap)
            findViewById<View>(R.id.bottom).visibility = if (w.isVisible(WindowInsets.Type.ime())) View.GONE else View.VISIBLE
            WindowInsets.CONSUMED
        }
    }

    private companion object { const val PICK = 1 }
}
