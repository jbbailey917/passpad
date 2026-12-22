package io.github.jbbailey917.passpad

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Replace [d] characters at [p] with [i]. */
data class Edit(val p: Int, val d: Int, val i: String) {
    fun apply(s: String) = s.substring(0, p) + i + s.substring(p + d)
}

fun diff(a: String, b: String): Edit? {
    if (a == b) return null
    var p = 0
    var x = a.length
    var y = b.length
    while (p < x && p < y && a[p] == b[p]) p++
    while (x > p && y > p && a[x - 1] == b[y - 1]) { x--; y-- }
    return Edit(p, x - p, b.substring(p, y))
}

/** Same rule as xform in passpad.py: s then c' gives the same text as c then s'. */
fun xform(s: Edit, c: Edit): Pair<Edit, Edit> {
    if (s.p + s.d <= c.p) return s to c.copy(p = c.p + s.i.length - s.d)
    if (c.p + c.d <= s.p) return s.copy(p = s.p + c.i.length - c.d) to c
    val p = minOf(s.p, c.p)
    val n = maxOf(s.p + s.d, c.p + c.d) - p
    val i = s.i + c.i
    return Edit(p, n - c.d + c.i.length, i) to Edit(p, n - s.d + s.i.length, i)
}

/** The shared text and the edits the server hasn't confirmed yet. No Android or network in here. */
class Pad(private val send: (String) -> Unit, private val show: (Edit) -> Unit) {
    var local = ""; private set
    var ready = false; private set
    private var cid = UUID.randomUUID().toString()
    private var shadow = ""                       // the server's text, as far as we know
    private var out = mutableListOf<Pair<Int, Edit>>() // sent or waiting, unconfirmed
    private var seq = 0
    private var got = 0
    private var fresh = true                      // after an app restart, ask for a full copy

    val unsent get() = out.isNotEmpty() || (!ready && shadow != local)

    fun hello() {
        send(JSONObject().put("c", cid).put("g", got).apply { if (fresh) put("new", true) }.toString())
    }

    fun offline() { ready = false }

    fun typed(text: String) {
        val e = diff(local, text) ?: return
        local = text
        push(e)
    }

    private fun push(e: Edit) {
        out.add(++seq to e)
        if (ready) transmit(seq, e)
    }

    private fun transmit(s: Int, e: Edit) {
        val json = JSONObject().put("p", e.p).put("d", e.d).put("i", e.i).put("s", s).put("g", got).toString()
        // One half of an emoji can be a whole edit; escape it so UTF-8 doesn't turn it into "?".
        send(if (json.none(Char::isSurrogate)) json else buildString {
            for (c in json) if (c.isSurrogate()) append("\\u%04x".format(c.code)) else append(c)
        })
    }

    private fun acked(n: Int) {
        while (out.isNotEmpty() && out[0].first <= n) shadow = out.removeAt(0).second.apply(shadow)
    }

    private fun remote(e: Edit) {
        local = e.apply(local)
        show(e)
    }

    /** Returns false if the connection has to be made again. */
    fun receive(m: JSONObject): Boolean {
        when {
            m.has("r") -> { // resumed: resend whatever the server missed
                if (fresh) { // server too old to know "new"; start over under another name
                    cid = UUID.randomUUID().toString()
                    got = 0
                    return false
                }
                acked(m.getInt("k"))
                ready = true
                for ((s, e) in out) transmit(s, e)
            }
            m.has("t") -> { // full copy: merge it with anything typed offline
                val text = m.getString("t")
                acked(m.getInt("k"))
                seq = maxOf(seq, m.getInt("k"))
                val mine = diff(shadow, local)
                val theirs = diff(shadow, text)
                shadow = text
                out.clear()
                got = 0
                ready = true
                fresh = false
                if (mine != null && theirs != null) {
                    if (text != local) {
                        val (a, b) = xform(theirs, mine)
                        remote(a)
                        push(b)
                    }
                } else if (theirs != null) remote(theirs)
                else if (mine != null) push(mine)
            }
            m.has("a") -> {
                acked(m.getInt("a"))
                if (m.has("p")) {
                    var e = Edit(m.getInt("p"), m.getInt("d"), m.getString("i"))
                    shadow = e.apply(shadow)
                    got = m.getInt("n")
                    for (k in out.indices) {
                        val (e2, mine) = xform(e, out[k].second)
                        e = e2
                        out[k] = out[k].first to mine
                    }
                    remote(e)
                    if (got % 50 == 0) send("{\"g\":$got}")
                }
            }
        }
        return true
    }

    fun save(): JSONObject = JSONObject().put("cid", cid).put("shadow", shadow).put("local", local).put("seq", seq)
        .put("out", JSONArray().apply {
            for ((s, e) in out) put(JSONArray().put(s).put(e.p).put(e.d).put(e.i))
        })

    fun load(o: JSONObject) {
        cid = o.getString("cid")
        shadow = o.getString("shadow")
        local = o.getString("local")
        seq = o.getInt("seq")
        val a = o.getJSONArray("out")
        out = MutableList(a.length()) {
            val e = a.getJSONArray(it)
            e.getInt(0) to Edit(e.getInt(1), e.getInt(2), e.getString(3))
        }
    }
}
