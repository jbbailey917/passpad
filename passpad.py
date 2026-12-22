#!/usr/bin/env python3
"""Passpad: one live text box and one file list, shared by all your devices.

  python3 passpad.py             run it (listens on this machine's Tailscale IP)
  python3 passpad.py --install   run it now and at every boot (systemd user service)
  python3 passpad.py --uninstall

Needs Python 3.9+ and nothing else. Data lives in ~/Passpad:
  text.txt   the text box
  files/     the shared files (drop files in here too, they show up)

There is no password: anyone who can reach the address can use it. By default
that is only your tailnet. Don't pass --host 0.0.0.0 on a network you don't trust.
"""
import argparse, asyncio, base64, contextlib, hashlib, http.client, ipaddress, json, os, shutil, signal
import socket, struct, subprocess, sys, uuid
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit

CHUNK = 256 * 1024
MAX_MSG = 16 * 1024 * 1024
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


# ---------- text sync ----------
# An edit is (pos, delete_count, insert). Positions count UTF-16 units, as
# browsers do, so the server keeps text as a str with one char per unit.
def units(s):
    if s.isascii():
        return s
    b = s.encode("utf-16-le", "surrogatepass")
    return "".join(map(chr, struct.unpack(f"<{len(b) // 2}H", b)))


def ununits(s):
    return s.encode("utf-16-le", "surrogatepass").decode("utf-16-le", "replace")


def apply(text, op):
    p, d, i = op
    return text[:p] + i + text[p + d:]


def xform(s, c):
    """Server edit s and client edit c start from the same text.
    Returns (s2, c2) so that s then c2 gives the same text as c then s2."""
    (sp, sd, si), (cp, cd, ci) = s, c
    if sp + sd <= cp:
        return s, (cp + len(si) - sd, cd, ci)
    if cp + cd <= sp:
        return (sp + len(ci) - cd, sd, si), c
    a, n = min(sp, cp), max(sp + sd, cp + cd) - min(sp, cp)
    return (a, n - cd + len(ci), si + ci), (a, n - sd + len(si), si + ci)


class Client:
    """One open page. Outlives its connection, so a dropped phone resumes exactly."""
    def __init__(self, writer):
        self.writer, self.cid, self.sent, self.out, self.left = writer, None, 0, [], 0

    def send(self, obj):
        self.frame(1, json.dumps(obj, separators=(",", ":")).encode())

    def frame(self, opcode, data):
        if not self.writer or self.writer.is_closing():
            return
        n = len(data)
        head = bytes([0x80 | opcode])
        if n < 126:
            head += bytes([n])
        elif n < 65536:
            head += b"\x7e" + struct.pack(">H", n)
        else:
            head += b"\x7f" + struct.pack(">Q", n)
        self.writer.write(head + data)
        if self.writer.transport.get_write_buffer_size() > 2 * MAX_MSG:
            self.writer.transport.abort()  # stuck client; it will reconnect


class App:
    def __init__(self, data):
        self.dir = data / "files"
        self.dir.mkdir(parents=True, exist_ok=True)
        for f in self.dir.glob(".*.part"):
            f.unlink()
        self.textfile = data / "text.txt"
        self.text = units(self.textfile.read_text("utf-8")) if self.textfile.exists() else ""
        self.clients, self.seen = {}, {}
        self.dirty = None
        self.files = self.scan()

    # text
    def save(self):
        self.dirty = None
        tmp = self.textfile.with_suffix(".tmp")
        tmp.write_text(ununits(self.text), "utf-8")
        tmp.replace(self.textfile)

    def edit(self, client, m):
        p, d, i = m["p"], m["d"], units(m["i"])
        client.out = [o for o in client.out if o[0] > m["g"]]
        op = (p, d, i)
        for o in client.out:
            o[1], op = xform(o[1], op)
        p, d, i = op
        if not (0 <= p <= p + d <= len(self.text)):
            raise ValueError("edit out of range")
        self.text = apply(self.text, op)
        self.seen[client.cid] = m["s"]
        client.send({"a": m["s"]})
        for c in self.clients.values():
            if c is not client:
                c.sent += 1
                c.out.append([c.sent, op])
                c.send({"a": self.seen.get(c.cid, 0), "n": c.sent, "p": p, "d": d, "i": i})
        if not self.dirty:
            self.dirty = asyncio.get_running_loop().call_later(0.3, self.save)

    def message(self, client, m):
        if "c" in m:
            cid = str(m["c"])[:64]
            old = self.clients.get(cid)
            if old and m.get("new"):  # the app restarted; give it a full copy
                if old.writer:
                    old.writer.transport.abort()
                old.writer = old = None
            if old:
                writer, old.writer = old.writer, client.writer
                if writer:
                    writer.transport.abort()
                old.out = [o for o in old.out if o[0] > m["g"]]
                seen = self.seen.get(cid, 0)
                old.send({"r": 1, "k": seen, "f": self.files})
                for n, (p, d, i) in old.out:
                    old.send({"a": seen, "n": n, "p": p, "d": d, "i": i})
                return old
            client.cid = cid
            self.clients[cid] = client
            client.send({"t": self.text, "k": self.seen.get(cid, 0), "f": self.files})
        elif "p" in m:
            self.edit(client, m)
        elif "g" in m:
            client.out = [o for o in client.out if o[0] > m["g"]]
        elif "ping" in m:
            client.send({"pong": 1})
        return client

    # files
    def scan(self):
        out = []
        for e in os.scandir(self.dir):
            try:
                if e.is_file(follow_symlinks=False) and not e.name.startswith("."):
                    st = e.stat()
                    e.name.encode()  # skip undecodable names
                    out.append([e.name, st.st_size, int(st.st_mtime)])
            except (OSError, UnicodeError):
                pass
        return sorted(out, key=lambda f: (-f[2], f[0]))

    def refresh(self):
        files = self.scan()
        if files != self.files:
            self.files = files
            for c in self.clients.values():
                c.send({"f": files})

    async def watch(self):
        while True:
            await asyncio.sleep(2)
            now = asyncio.get_running_loop().time()
            for cid, c in list(self.clients.items()):
                if not c.writer and (now - c.left > 600 or len(c.out) > 5000):
                    del self.clients[cid]  # it gets a fresh copy when it returns
            if self.clients:
                self.refresh()

    def free_name(self, name):
        name = "".join(ch for ch in name.replace("\\", "/").split("/")[-1] if ch.isprintable())
        name = name.strip().lstrip(".") or "file"
        stem, ext = os.path.splitext(name)
        stem = stem.encode()[:180].decode(errors="ignore")
        ext = ext.encode()[:40].decode(errors="ignore")
        name, n = stem + ext, 2
        while os.path.lexists(self.dir / name):
            name, n = f"{stem} ({n}){ext}", n + 1
        return self.dir / name

    def find(self, name):
        if "/" in name or "\0" in name or name.startswith("."):
            return None
        p = self.dir / name
        return p if p.is_file() and not p.is_symlink() else None

    # http
    async def handle(self, r, w):
        try:
            await self.request(r, w)
            await w.drain()
        except (OSError, asyncio.IncompleteReadError, asyncio.LimitOverrunError,
                ValueError, KeyError, TypeError):
            pass
        finally:
            await self.finish(r, w)

    async def finish(self, r, w):
        """Say we're done, then wait for the other side to hang up. Closing first leaves the
        end of a download to the kernel, and some hosts drop packets of a closed socket."""
        try:
            w.write_eof()
            async with asyncio.timeout(120) if hasattr(asyncio, "timeout") else contextlib.nullcontext():
                while await r.read(CHUNK):
                    pass
        except (OSError, RuntimeError, TimeoutError):
            pass
        finally:
            w.close()

    def reply(self, w, code, body=b"", ctype="text/plain; charset=utf-8", extra=""):
        w.write((f"HTTP/1.1 {code}\r\nContent-Type: {ctype}\r\nContent-Length: {len(body)}\r\n"
                 f"Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
                 f"X-Frame-Options: DENY\r\nConnection: close\r\n{extra}\r\n").encode() + body)

    async def request(self, r, w):
        head = (await asyncio.wait_for(r.readuntil(b"\r\n\r\n"), 30)).decode("latin-1")
        lines = head.split("\r\n")
        method, target, _ = lines[0].split(" ")
        h = {}
        for line in lines[1:]:
            k, _, v = line.partition(":")
            h[k.strip().lower()] = v.strip()
        # Stop other websites open in your browser from talking to this server.
        host = h.get("host", "")
        origin = h.get("origin")
        if not good_host(host) or (origin and urlsplit(origin).netloc != host):
            return self.reply(w, "403 Forbidden", b"Open this by IP, machine name or .ts.net name.")
        path = urlsplit(target).path
        if path == "/ws" and h.get("upgrade", "").lower() == "websocket":
            return await self.websocket(r, w, h)
        if path == "/" and method == "GET":
            return self.reply(w, "200 OK", PAGE.encode(), "text/html; charset=utf-8")
        if path == "/icon.svg":
            return self.reply(w, "200 OK", ICON.encode(), "image/svg+xml")
        if path in PNG:
            return self.reply(w, "200 OK", PNG[path], "image/png")
        if path == "/manifest.json":
            return self.reply(w, "200 OK", MANIFEST.encode(), "application/manifest+json")
        if path.startswith("/f/"):
            name = unquote(path[3:])
            if method == "PUT":
                return await self.upload(r, w, h, name)
            f = self.find(name)
            if f and method == "GET":
                return await self.download(w, h, f)
            if f and method == "DELETE":
                f.unlink()
                self.refresh()
                return self.reply(w, "200 OK")
        self.reply(w, "404 Not Found", b"Not found")

    async def upload(self, r, w, h, name):
        left = int(h["content-length"])
        if left > shutil.disk_usage(self.dir).free - 100 * 1024 * 1024:
            return self.reply(w, "507 Insufficient Storage", b"Not enough disk space")
        tmp = self.dir / f".{uuid.uuid4().hex}.part"
        try:
            with open(tmp, "wb") as f:
                while left:
                    data = await r.read(min(left, CHUNK))
                    if not data:
                        return
                    await asyncio.to_thread(f.write, data)
                    left -= len(data)
            tmp.rename(self.free_name(name))
        finally:
            tmp.unlink(missing_ok=True)
        self.refresh()
        self.reply(w, "200 OK")

    async def download(self, w, h, path):
        with open(path, "rb") as f:
            size = os.fstat(f.fileno()).st_size
            start, end, code, extra = 0, size - 1, "200 OK", ""
            rng = h.get("range", "")
            if rng.startswith("bytes=") and "," not in rng and size:
                a, _, b = rng[6:].partition("-")
                if a:
                    start, end = int(a), min(int(b), size - 1) if b else size - 1
                else:
                    start = max(0, size - int(b))
                if start > end:
                    return self.reply(w, "416 Range Not Satisfiable", extra=f"Content-Range: bytes */{size}\r\n")
                code, extra = "206 Partial Content", f"Content-Range: bytes {start}-{end}/{size}\r\n"
            left = end - start + 1
            w.write((f"HTTP/1.1 {code}\r\nContent-Type: application/octet-stream\r\n"
                     f"Content-Length: {left}\r\nAccept-Ranges: bytes\r\n{extra}"
                     f"ETag: \"{size}-{os.fstat(f.fileno()).st_mtime_ns}\"\r\n"
                     f"Content-Disposition: attachment; filename*=UTF-8''{quote(path.name, safe='')}\r\n"
                     f"X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").encode())
            f.seek(start)
            while left > 0:
                data = await asyncio.to_thread(f.read, min(left, CHUNK))
                if not data:
                    break
                w.write(data)
                await w.drain()
                left -= len(data)

    async def websocket(self, r, w, h):
        key = base64.b64encode(hashlib.sha1((h["sec-websocket-key"] + WS_GUID).encode()).digest()).decode()
        w.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                 f"Connection: Upgrade\r\nSec-WebSocket-Accept: {key}\r\n\r\n").encode())
        client, parts = Client(w), b""
        try:
            while True:
                b0, b1 = await r.readexactly(2)
                n = b1 & 127
                if n == 126:
                    n, = struct.unpack(">H", await r.readexactly(2))
                elif n == 127:
                    n, = struct.unpack(">Q", await r.readexactly(8))
                if not b1 & 128 or n + len(parts) > MAX_MSG:
                    return
                mask = await r.readexactly(4)
                data = await r.readexactly(n)
                if n:
                    m = (mask * (n // 4 + 1))[:n]
                    data = (int.from_bytes(data, "big") ^ int.from_bytes(m, "big")).to_bytes(n, "big")
                op = b0 & 15
                if op == 8:
                    return client.frame(8, data[:2])
                if op == 9:
                    client.frame(10, data)
                elif op in (0, 1):
                    parts += data
                    if b0 & 128:
                        msg, parts = json.loads(parts), b""
                        if client.writer is not w:
                            return  # replaced by a newer connection
                        client = self.message(client, msg)
        finally:
            if client.writer is w:
                client.writer, client.left = None, asyncio.get_running_loop().time()


def good_host(host):
    name = (urlsplit("//" + host).hostname or "").rstrip(".")
    if name and "." not in name and ":" not in name or name.endswith((".ts.net", ".local")):
        return True
    try:
        ipaddress.ip_address(name)
        return True
    except ValueError:
        return False


# ---------- page ----------
ICON = '''<svg xmlns="http://www.w3.org/2000/svg" viewBox="16 16 76 76"><rect x="16" y="16" width="76" height="76" rx="17" fill="#0f4f41"/><g fill="none" stroke-width="9" stroke-linecap="round" stroke-linejoin="round"><path d="M46 33h12a16.5 16.5 0 0 1 0 33H46" stroke="#fbf7ec"/><path d="M33.5 33v42" stroke="#ff7a52"/></g></svg>'''
PNG = {  # full-bleed, for home screens (iPhones ignore the SVG)
    "/icon-180.png": base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAALQAAAC0CAMAAAAKE/YAAAAAYFBMVEX79+z49erw7+Tl6NzV3NDF0cW8yr6zxLisv7Okua2Xr6ODopZtkoVchX"
    "hPfG//elL8elLgdVB2YUhQW0VOWkZEdWc7Z1cwVUMuZVcsZFYmX1EeWUwfVEQSUUMUT0IPT0HvRLYMAAADcUlEQVR42u3ca3fiIBAGYHLRJiEX"
    "4zZqoMj//5d1T3e7rYJVUGZy9p2v+fIczoQAGUbYBYYAGmiggQYaaKCBBhpooIEGGmiggQYaaKCBBhpooIEGOjX6uN8f3U/0wRtKE6KP23EzDJ"
    "tx+3b+ZNcU4moUq1p2MwH6dRz+xLj99sA0mbgpyrrTadHbzfAvvqr1StweedWZdOjXr+Zv6krcF4XUidDH8Zt52HzmdSfujlyqJOjtcBafQ10K"
    "EcI2CdDjOXr8O3GIsCinp6OPm3P0sP940orQaMyT0W8X5uH144kMRoty91z0/hL9Kxot8o4I3YqYaGnQUxRaSBJ02JT35XUkQcflR9BYx6PNOr"
    "k6Hm1VZIJkHQHa6ipOnR8I0KcppMpj1KWhQJ8yezf1vuhaWZWPnEIehf4xVLu+sr+ZeKJ/u5v8MQmSEn16Zb27SckXfXplPcmdK8Zoq+v4oU6O"
    "9i1mc80a7VmtSN5o91gXhjfaOvO6Z47WrjmkZo62UxbzKhKhbeMY6o47WuURyyYqtGuoS/bo2ZHVijvarsOTmg7dhn8U6dBz+ExNh3ac8qz4oy"
    "/38AV/9OWyKeePdryJhj3a8YdJs0f3l+h5iSOtlpjTeoHojP/s0SxxylsHr03p0OZyG/DCHj2Fb13o0DL8ryIZ2hThp9RkaMf3MDfc0Y4aojX3"
    "jW0fcwRJhDZlzI8XIrTr3LRkfpbnOsq744CaBK2c9ZIH1mjnQe/tcwcJ2lMx2XNGz+6fcivLGN156n87vmjl+Yt410CnRWvpK7POJqbogyweVD"
    "uRCK17ea3KutAUaNU2deWL9eqH4vust+nRc5WJlPVij0B3UQVMp5nDpEf3ccMsSpW+xE1FjnNxsOnRdWRR3kRQtqnz5OZ4dBeXG7vFVaqLcqYp"
    "+m4izJVe3J2ALKy2njSnIy66RKNV2Kclb42lQ9uQ4umsVgnubl1BH+6eqLNmTnJL7trao7v3Zl/cFbkHrfLa29O6qCdrLQe03d10AaN4aXfGWi"
    "7oE1tWa29UdSPbSVmb+GLwM37JAQ000EAD/Z+j/VewGaP9l905d1LxthXgjPY3cGCM9rfK4Nxox9+UhHN3IG/7F9YtjbyNdlj3YfK3NFpq8yi0"
    "6QIaaKCBBhpooIEGGmiggQYaaKCBBhpooIEGGmiggQb66fEO0X1dOZngMP8AAAAASUVORK5CYII="),
    "/icon-512.png": base64.b64decode(
    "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"
    "lMXfIAAAAASUVORK5CYII="),
}
MANIFEST = json.dumps({"name": "Passpad", "short_name": "Passpad", "start_url": "/", "display": "standalone",
                       "background_color": "#161a19", "theme_color": "#161a19",
                       "icons": [
                           {"src": "/icon.svg", "sizes": "any", "type": "image/svg+xml"},
                           {"src": "/icon-512.png", "sizes": "512x512", "type": "image/png", "purpose": "any maskable"}]})
PAGE = r"""<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,interactive-widget=resizes-content">
<title>Passpad</title><link rel="icon" href="/icon.svg"><link rel="apple-touch-icon" href="/icon-180.png"><link rel="manifest" href="/manifest.json">
<meta name="apple-mobile-web-app-title" content="Passpad">
<style>
:root{color-scheme:light dark;--bg:light-dark(#f3f5f4,#161a19);--box:light-dark(#fff,#1f2523);
--ink:light-dark(#17201d,#e6ecea);--dim:light-dark(#5c6965,#94a29d);--line:light-dark(#d5dcd9,#333c39);--go:light-dark(#1d6f5c,#5cc7ab)}
*{box-sizing:border-box}
body{margin:0;height:100dvh;display:flex;flex-direction:column;gap:10px;padding:12px;max-width:1000px;margin:auto;
background:var(--bg);color:var(--ink);font:16px/1.45 system-ui,sans-serif}
textarea{flex:3 1 0;min-height:90px;width:100%;resize:none;padding:14px;border:1px solid var(--line);border-radius:10px;
background:var(--box);color:inherit;font:17px/1.5 system-ui,sans-serif}
textarea:focus-visible,button:focus-visible,a:focus-visible{outline:2px solid var(--go);outline-offset:1px}
.bar{display:flex;gap:8px;align-items:center}
#state{flex:1;color:var(--dim);font-size:14px}
#state.off{color:light-dark(#b3261e,#ff9a8f);font-weight:600}
button{font:inherit;font-size:15px;min-height:42px;padding:0 14px;border:1px solid var(--line);border-radius:8px;
background:var(--box);color:inherit;cursor:pointer}
#add{background:light-dark(#1d6f5c,#2b8a73);border-color:transparent;color:#fff}
#files{flex:2 1 0;min-height:0;overflow:auto;margin:0;padding:0;list-style:none;border:1px solid var(--line);
border-radius:10px;background:var(--box)}
li{display:flex;align-items:center;gap:8px;padding:4px 6px 4px 14px;border-bottom:1px solid var(--line)}
li a{flex:1;min-width:0;padding:8px 0;color:inherit;text-decoration:none;overflow-wrap:anywhere}
li a:hover{color:var(--go)}
li small{color:var(--dim);white-space:nowrap}
li button{border:0;background:none;color:var(--dim);padding:0 10px}
.empty{padding:16px 14px;color:var(--dim);border:0}
progress{width:90px;accent-color:var(--go)}
body.drag textarea,body.drag #files{border:2px dashed var(--go)}
@media(max-height:430px){#files{display:none}}
</style></head><body>
<textarea id="t" aria-label="Shared text" placeholder="Type here. It shows up on your other devices as you type." autocomplete="off" autofocus></textarea>
<div class="bar"><span id="state" role="status">Connecting…</span>
<button id="copy">Copy</button><button id="clear">Clear</button><button id="add">Add files</button></div>
<ul id="files"></ul><input id="pick" type="file" multiple hidden>
<script>
const $=id=>document.getElementById(id),T=$('t');
// ---- text: each keystroke goes out at once; edits from both sides are merged ----
const cid=[...crypto.getRandomValues(new Uint8Array(12))].map(b=>b.toString(16)).join('-');
let ws,ready=false,local=T.value='',shadow='',out=[],seq=0,got=0,retry=0,pongTimer,retryTimer;
const apply=(s,o)=>s.slice(0,o.p)+o.i+s.slice(o.p+o.d);
function diff(a,b){
  if(a===b)return null;
  let p=0,x=a.length,y=b.length;
  while(p<x&&p<y&&a.charCodeAt(p)===b.charCodeAt(p))p++;
  while(x>p&&y>p&&a.charCodeAt(x-1)===b.charCodeAt(y-1)){x--;y--}
  return{p,d:x-p,i:b.slice(p,y)};
}
function xform(s,c){ // same rule as the server
  if(s.p+s.d<=c.p)return[s,{...c,p:c.p+s.i.length-s.d}];
  if(c.p+c.d<=s.p)return[{...s,p:s.p+c.i.length-c.d},c];
  const p=Math.min(s.p,c.p),n=Math.max(s.p+s.d,c.p+c.d)-p,i=s.i+c.i;
  return[{...s,p,d:n-c.d+c.i.length,i},{...c,p,d:n-s.d+s.i.length,i}];
}
function push(o){o={...o,s:++seq};out.push(o);if(ready)ws.send(JSON.stringify({...o,g:got}))}
function typed(){
  const v=T.value,o=diff(local,v);local=v;
  if(o)push(o);
}
function show(o){
  const end=T.scrollHeight-T.scrollTop-T.clientHeight<30;
  T.setRangeText(o.i,o.p,o.p+o.d,'preserve');local=T.value;
  if(end&&document.activeElement!==T)T.scrollTop=T.scrollHeight;
}
function acked(n){while(out.length&&out[0].s<=n)shadow=apply(shadow,out.shift())}
function receive(m){
  clearTimeout(pongTimer);pongTimer=0;
  if('r'in m){ // resume: resend whatever the server missed
    acked(m.k);ready=true;retry=0;
    for(const o of out)ws.send(JSON.stringify({...o,g:got}));
    status();
  }else if('t'in m){
    acked(m.k);
    const mine=diff(shadow,local),theirs=diff(shadow,m.t);
    shadow=m.t;out=[];got=0;ready=true;retry=0;
    if(mine&&theirs&&m.t!==local){const[a,b]=xform(theirs,mine);show(a);push(b)}
    else if(theirs&&!mine)show(theirs);
    else if(mine&&!theirs)push(mine);
    status();
  }else if('a'in m){
    acked(m.a);
    if('p'in m){
      let o={p:m.p,d:m.d,i:m.i};shadow=apply(shadow,o);got=m.n;
      out=out.map(c=>{let r;[o,r]=xform(o,c);return r});
      show(o);
      if(got%50===0)ws.send(JSON.stringify({g:got}));
    }
  }
  if(m.f)list(m.f);
}
function status(){$('state').textContent=ready?'Live':'Offline, reconnecting…';$('state').className=ready?'':'off'}
function connect(){
  clearTimeout(retryTimer);clearTimeout(pongTimer);pongTimer=0;
  if(ws){ws.onclose=ws.onmessage=null;ws.close()}
  ready=false;
  const w=ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws');
  w.onopen=()=>w.send(JSON.stringify({c:cid,g:got}));
  w.onmessage=e=>receive(JSON.parse(e.data));
  w.onclose=()=>{ready=false;status();retryTimer=setTimeout(connect,Math.min(3000,200*2**retry++))};
  pongTimer=setTimeout(connect,5000);
}
function check(){
  if(document.hidden)return;
  if(!ready){if(ws.readyState>1)connect();return}
  ws.send('{"ping":1}');
  if(!pongTimer)pongTimer=setTimeout(()=>{ready=false;status();connect()},2500);
}
T.addEventListener('input',typed);
document.addEventListener('visibilitychange',check);addEventListener('online',check);addEventListener('pageshow',check);
setInterval(check,5000);connect();
// ---- buttons ----
function flash(b,s,back){b.textContent=s;clearTimeout(b.tm);b.tm=setTimeout(()=>{b.textContent=back;b.undo=null},b.undo!=null?6000:1200)}
$('copy').onclick=async e=>{
  let ok=true;
  try{await navigator.clipboard.writeText(T.value)}
  catch{ // plain http has no clipboard API
    const x=document.createElement('textarea');x.value=T.value;x.readOnly=true;x.style='position:fixed;top:0;opacity:0';
    document.body.append(x);x.select();ok=document.execCommand('copy');x.remove();
  }
  flash($('copy'),ok?'Copied':'Copy failed','Copy');
};
$('clear').onclick=()=>{
  const b=$('clear');
  if(b.undo!=null){T.value=b.undo+T.value;b.undo=null;typed();clearTimeout(b.tm);b.textContent='Clear';return}
  if(!T.value)return;
  b.undo=T.value;T.value='';typed();flash(b,'Undo','Clear');T.focus();
};
// ---- files ----
const L=$('files'),ups=new Set;let files=[];
const size=n=>{let i=0;while(n>=1000&&i<4){n/=1000;i++}return(i&&n<10?n.toFixed(1):Math.round(n))+' '+['B','KB','MB','GB','TB'][i]};
const el=(t,p)=>Object.assign(document.createElement(t),p);
function list(f){files=f;draw()}
function draw(){
  const rows=[...ups].map(u=>u.li);
  for(const[n,s]of files){
    const li=el('li'),url='/f/'+encodeURIComponent(n),x=el('button',{textContent:'✕',ariaLabel:'Delete '+n});
    x.onclick=async()=>{
      if(!x.sure){x.sure=1;x.textContent='Delete?';setTimeout(()=>{x.sure=0;x.textContent='✕'},3000);return}
      await fetch(url,{method:'DELETE'}).catch(()=>{});
    };
    li.append(el('a',{href:url,download:n,textContent:n}),el('small',{textContent:size(s)}),x);rows.push(li);
  }
  if(!rows.length)rows.push(el('li',{className:'empty',textContent:'No files yet. Add some, or drop or paste them anywhere on this page.'}));
  L.replaceChildren(...rows);
}
const queue=[];let active=0;
function send(fs){
  for(const f of fs){
    const u={f,li:el('li'),bar:el('progress',{max:1,value:0}),x:el('button',{textContent:'✕',ariaLabel:'Cancel '+f.name})};
    u.li.append(el('a',{textContent:f.name}),u.bar,u.x);ups.add(u);queue.push(u);
    u.x.onclick=()=>{u.xhr?.abort();ups.delete(u);const i=queue.indexOf(u);if(i>=0)queue.splice(i,1);draw()};
  }
  draw();next();
}
function next(){
  while(active<2&&queue.length){
    const u=queue.shift(),r=u.xhr=new XMLHttpRequest;active++;
    r.upload.onprogress=e=>{if(e.total)u.bar.value=e.loaded/e.total};
    r.onloadend=()=>{active--;
      if(r.status===200)ups.delete(u);
      else if(ups.has(u))u.bar.replaceWith(el('small',{textContent:r.status===507?'Disk full':'Failed'}));
      draw();next()};
    r.open('PUT','/f/'+encodeURIComponent(u.f.name));r.send(u.f);
  }
}
$('add').onclick=()=>$('pick').click();
$('pick').onchange=e=>{send([...e.target.files]);e.target.value=''};
addEventListener('paste',e=>{const f=[...e.clipboardData.files];if(f.length&&!e.clipboardData.getData('text/plain')){e.preventDefault();send(f)}});
const hasFiles=e=>e.dataTransfer?.types.includes('Files');
addEventListener('dragover',e=>{if(hasFiles(e)){e.preventDefault();document.body.classList.add('drag')}});
addEventListener('dragleave',e=>{if(!e.relatedTarget)document.body.classList.remove('drag')});
addEventListener('drop',e=>{if(hasFiles(e)){e.preventDefault();document.body.classList.remove('drag');send([...e.dataTransfer.files])}});
addEventListener('beforeunload',e=>{if(active)e.preventDefault()});
draw();
</script></body></html>"""


# ---------- start ----------
def tailscale_ip():
    try:
        out = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=10).stdout.split()
        return out[0] if out else None
    except (OSError, subprocess.TimeoutExpired):
        return None


def install(a):
    dest = Path.home() / ".local/share/passpad/passpad.py"
    dest.parent.mkdir(parents=True, exist_ok=True)
    if Path(__file__).resolve() != dest.resolve():
        shutil.copy(__file__, dest)
    unit = Path.home() / ".config/systemd/user/passpad.service"
    unit.parent.mkdir(parents=True, exist_ok=True)
    args = [sys.executable, str(dest), "--port", str(a.port), "--data", str(a.data)]
    args += ["--host", a.host] if a.host else []
    line = " ".join('"' + x.replace("%", "%%") + '"' for x in args)
    unit.write_text(f"[Unit]\nDescription=Passpad\nStartLimitIntervalSec=0\n\n[Service]\nExecStart={line}\n"
                    "Restart=always\nRestartSec=3\n\n[Install]\nWantedBy=default.target\n")
    ctl = ["systemctl", "--user"]
    subprocess.run(ctl + ["daemon-reload"], check=True)
    subprocess.run(ctl + ["enable", "passpad"], check=True)
    subprocess.run(ctl + ["restart", "passpad"], check=True)
    if subprocess.run(["loginctl", "enable-linger"]).returncode:
        print("To start it at boot before you log in, run:  sudo loginctl enable-linger $USER")
    host = a.host or tailscale_ip()
    print(f"Installed. Open http://{host or '<tailscale-ip>'}:{a.port} on your PC and phone.")
    if not host:
        print("Tailscale has no IP yet; Passpad keeps retrying until it does.")


def uninstall():
    subprocess.run(["systemctl", "--user", "disable", "--now", "passpad"])
    (Path.home() / ".config/systemd/user/passpad.service").unlink(missing_ok=True)
    print("Removed the service. Your text and files are untouched.")


async def serve(a):
    host = a.host or tailscale_ip()
    if not host:
        sys.exit("No Tailscale IP found. Is Tailscale up? Or choose an address with --host.")
    app = App(a.data)
    server = await asyncio.start_server(app.handle, host, a.port, limit=1024 * 1024)
    print(f"Passpad is at http://{host}:{a.port}  (or http://{socket.gethostname()}:{a.port} with MagicDNS)", flush=True)
    stop = asyncio.Event()
    for s in (signal.SIGINT, signal.SIGTERM):
        asyncio.get_running_loop().add_signal_handler(s, stop.set)
    watcher = asyncio.create_task(app.watch())
    await stop.wait()
    watcher.cancel()
    server.close()
    app.save()
    os._exit(0)  # don't wait on open connections


def check(a):
    """Exit 0 if the running server answers (used by the Docker health check)."""
    host = a.host or tailscale_ip()
    try:
        c = http.client.HTTPConnection("127.0.0.1" if host == "0.0.0.0" else host, a.port, timeout=4)
        c.request("GET", "/icon.svg")
        sys.exit(c.getresponse().status != 200)
    except (OSError, TypeError):
        sys.exit(1)


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="One live text box and one file list for all your devices.")
    ap.add_argument("--host", default=os.environ.get("PASSPAD_HOST") or None,
                    help="address to listen on (default: this machine's Tailscale IP)")
    ap.add_argument("--port", type=int, default=int(os.environ.get("PASSPAD_PORT") or 8765))
    ap.add_argument("--data", type=lambda p: Path(p).expanduser().resolve(), default=Path.home() / "Passpad")
    ap.add_argument("--install", action="store_true")
    ap.add_argument("--uninstall", action="store_true")
    ap.add_argument("--check", action="store_true", help="exit 0 if the server is answering")
    a = ap.parse_args()
    if a.check:
        check(a)
    elif a.install:
        install(a)
    elif a.uninstall:
        uninstall()
    else:
        asyncio.run(serve(a))
