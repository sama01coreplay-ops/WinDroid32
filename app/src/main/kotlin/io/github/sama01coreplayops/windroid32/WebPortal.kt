package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Lightweight on-demand HTTP Device Portal for WinDroid.
 *
 * Replaces Windows' kernel-mode `WebManagement` (`http.sys`) with a zero-dependency local/LAN web portal:
 * - Browse, upload, download, and delete files in Windows' Public folders (`Downloads`, `Documents`, `Pictures`, `Videos`, `Music`)
 * - Upload & install `.appx`, `.appxbundle`, `.msix`, `.msixbundle`, `.xap`, `.cer`, and `.zip` packages directly into Windows
 * - Accessible from any PC/device on the same Wi-Fi (`http://<phone-ip>:8080`) or from Edge inside Windows (`http://127.0.0.1:8080`)
 */
class WebPortal private constructor(private val context: Context) {
    @Volatile var running: Boolean = false
        private set
    @Volatile var port: Int = DEFAULT_PORT
        private set

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val sock = openServerSocket() ?: return false
        server = sock
        port = sock.localPort
        running = true
        acceptThread = Thread({
            Log.i(TAG, "Web Portal listening on port $port")
            while (running) {
                val client = try {
                    sock.accept()
                } catch (_: IOException) {
                    break
                }
                pool.execute { handleClient(client) }
            }
            running = false
            notifyListeners()
        }, "web-portal").apply { start() }
        notifyListeners()
        return true
    }

    @Synchronized
    fun stop() {
        if (!running && server == null) return
        running = false
        runCatching { server?.close() }
        server = null
        acceptThread = null
        notifyListeners()
    }

    fun urls(): List<String> {
        val list = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        list += "http://${a.hostAddress}:$port"
                    }
                }
            }
        }
        list += "http://127.0.0.1:$port"
        return list.distinct()
    }

    fun primaryUrl(): String = urls().firstOrNull() ?: "http://127.0.0.1:$port"

    private fun openServerSocket(): ServerSocket? {
        for (p in DEFAULT_PORT..(DEFAULT_PORT + 10)) {
            runCatching {
                return ServerSocket(p).apply { reuseAddress = true }
            }
        }
        return runCatching { ServerSocket(0) }.getOrNull()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 60_000
            val input = BufferedInputStream(s.getInputStream(), 65536)
            val output = BufferedOutputStream(s.getOutputStream(), 65536)
            try {
                val reqLine = readLine(input) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val path = rawTarget.substringBefore('?')
                val query = parseQuery(rawTarget.substringAfter('?', ""))

                when {
                    method == "GET" && (path == "/" || path == "/index.html") ->
                        sendBytes(output, 200, "text/html; charset=utf-8", HTML_PAGE.toByteArray(Charsets.UTF_8))
                    method == "GET" && path == "/api/info" -> handleInfo(output)
                    method == "GET" && path == "/api/files" -> handleListFiles(output, query["dir"].orEmpty())
                    method == "GET" && path == "/api/download" -> handleDownload(output, query["path"].orEmpty())
                    method == "POST" && path == "/api/upload" -> handleUpload(input, output, contentLength, query["dir"].orEmpty(), query["name"].orEmpty())
                    method == "POST" && path == "/api/mkdir" -> handleMkdir(output, query["dir"].orEmpty(), query["name"].orEmpty())
                    method == "DELETE" && path == "/api/files" -> handleDelete(output, query["path"].orEmpty())
                    method == "POST" && path == "/api/install" -> handleInstall(input, output, contentLength, query["name"].orEmpty(), query["mode"].orEmpty())
                    method == "GET" && path == "/api/job" -> handleJobStatus(output, query["id"].orEmpty())
                    method == "GET" && path == "/api/log" -> {
                        val text = Windows.tail(Windows(context).kernelLog, 32_000)
                        sendBytes(output, 200, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))
                    }
                    else -> sendJson(output, 404, """{"error":"Not found"}""")
                }
            } catch (e: Exception) {
                Log.w(TAG, "request failed: ${e.message}")
                runCatching { sendJson(output, 500, """{"error":${jsonStr(e.message ?: "$e")}}""") }
            }
        }
    }

    private fun handleInfo(out: BufferedOutputStream) {
        val state = Session.get(context).state
        val ready = WindowsFiles.publicRoot(context) != null
        sendJson(
            out,
            200,
            """{"running":${state == Session.State.Running},"state":${jsonStr(state.toString())},"driveReady":$ready,"folders":[${
                WindowsFiles.PUBLIC_FOLDERS.joinToString(",") { jsonStr(it) }
            }]}""",
        )
    }

    private fun resolvePublicPath(rel: String): Pair<File, File>? {
        val pub = WindowsFiles.publicRoot(context) ?: return null
        val clean = rel.replace('\\', '/').trim('/')
        val target = if (clean.isEmpty()) pub else File(pub, clean)
        if (!WindowsFiles.isInside(pub, target)) return null
        return pub to target
    }

    private fun handleListFiles(out: BufferedOutputStream, dir: String) {
        val resolved = resolvePublicPath(dir) ?: return sendJson(out, 400, """{"error":"Windows drive not ready or invalid path"}""")
        val (pub, folder) = resolved
        if (!folder.isDirectory) return sendJson(out, 404, """{"error":"Folder not found"}""")
        val items = folder.listFiles()
            ?.filterNot { it.name.equals("desktop.ini", ignoreCase = true) || it.name.startsWith('.') }
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            .orEmpty()
        val relBase = folder.canonicalPath.removePrefix(pub.canonicalPath).trim('/')
        val jsonItems = items.joinToString(",") { f ->
            val relPath = if (relBase.isEmpty()) f.name else "$relBase/${f.name}"
            """{"name":${jsonStr(f.name)},"path":${jsonStr(relPath)},"dir":${f.isDirectory},"size":${if (f.isDirectory) 0 else f.length()},"mtime":${f.lastModified()},"installable":${!f.isDirectory && WindowsFiles.isInstallableCandidate(f.name)}}"""
        }
        sendJson(out, 200, """{"dir":${jsonStr(relBase)},"items":[$jsonItems]}""")
    }

    private fun handleDownload(out: BufferedOutputStream, relPath: String) {
        val (_, file) = resolvePublicPath(relPath) ?: return sendJson(out, 400, """{"error":"Invalid path"}""")
        if (!file.isFile) return sendJson(out, 404, """{"error":"File not found"}""")
        val mime = WindowsFiles.mimeTypeFor(file.name)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"${file.name.replace("\"", "_")}\"\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        FileInputStream(file).use { it.copyTo(out, 128 * 1024) }
        out.flush()
    }

    private fun handleUpload(input: BufferedInputStream, out: BufferedOutputStream, len: Long, dir: String, rawName: String) {
        val (_, folder) = resolvePublicPath(dir.ifBlank { "Downloads" })
            ?: return sendJson(out, 400, """{"error":"Windows drive not ready"}""")
        folder.mkdirs()
        val name = rawName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "upload_${System.currentTimeMillis()}" }
        val dst = WindowsFiles.uniqueFile(folder, name)
        val tmp = File(folder, ".${dst.name}.part")
        try {
            copyExact(input, tmp, len)
            if (!tmp.renameTo(dst)) throw IOException("Could not save file")
            sendJson(out, 200, """{"ok":true,"name":${jsonStr(dst.name)},"size":${dst.length()}}""")
        } catch (e: Exception) {
            tmp.delete()
            sendJson(out, 500, """{"error":${jsonStr(e.message ?: "$e")}}""")
        }
    }

    private fun handleMkdir(out: BufferedOutputStream, dir: String, name: String) {
        val (_, folder) = resolvePublicPath(dir.ifBlank { "Downloads" })
            ?: return sendJson(out, 400, """{"error":"Invalid path"}""")
        val clean = SharedFiles.named(name)
        val target = File(folder, clean)
        if (!WindowsFiles.isInside(folder, target)) return sendJson(out, 400, """{"error":"Invalid folder name"}""")
        if (!target.mkdirs() && !target.isDirectory) return sendJson(out, 500, """{"error":"Could not create folder"}""")
        sendJson(out, 200, """{"ok":true,"name":${jsonStr(clean)}}""")
    }

    private fun handleDelete(out: BufferedOutputStream, relPath: String) {
        val (pub, target) = resolvePublicPath(relPath) ?: return sendJson(out, 400, """{"error":"Invalid path"}""")
        if (target == pub || target.parentFile == pub) {
            return sendJson(out, 403, """{"error":"Cannot delete top-level Windows folder"}""")
        }
        if (!target.exists()) return sendJson(out, 404, """{"error":"Not found"}""")
        WindowsFiles.deleteRecursivelySafe(target)
        sendJson(out, 200, """{"ok":true}""")
    }

    private fun handleInstall(input: BufferedInputStream, out: BufferedOutputStream, len: Long, rawName: String, modeStr: String) {
        val downloads = WindowsFiles.publicFolder(context, "Downloads")
            ?: return sendJson(out, 400, """{"error":"Windows drive not ready"}""")
        val name = rawName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "app.appx" }
        val tmpDir = File(context.cacheDir, "portal_install").apply { mkdirs() }
        val staged = WindowsFiles.uniqueFile(tmpDir, name)
        try {
            if (len > 0L) {
                copyExact(input, staged, len)
            } else {
                // Allow installing an already-existing file inside Public folders via ?path=...
                return sendJson(out, 400, """{"error":"Empty upload"}""")
            }
            val mode = when (modeStr.lowercase()) {
                "loose" -> AppInstaller.Mode.LOOSE_DEV
                "package" -> AppInstaller.Mode.SIGNED_ONLY
                else -> AppInstaller.Mode.AUTO
            }
            val jobId = AppInstaller.prepareAndQueue(context, staged, mode)
            staged.delete()
            val runningNow = Session.get(context).state == Session.State.Running
            sendJson(out, 200, """{"ok":true,"jobId":${jsonStr(jobId)},"windowsRunning":$runningNow,"downloadsDir":${jsonStr(downloads.name)}}""")
        } catch (e: Exception) {
            staged.delete()
            sendJson(out, 500, """{"error":${jsonStr(e.message ?: "$e")}}""")
        }
    }

    private fun handleJobStatus(out: BufferedOutputStream, jobId: String) {
        if (jobId.isBlank() || jobId.contains('/') || jobId.contains("..")) {
            return sendJson(out, 400, """{"error":"Invalid job id"}""")
        }
        val st = AppInstaller.readStatus(context, jobId)
            ?: return sendJson(out, 404, """{"error":"Job not found"}""")
        sendJson(
            out,
            200,
            """{"jobId":${jsonStr(st.jobId)},"state":${jsonStr(st.state)},"step":${jsonStr(st.step)},"hr":${jsonStr(st.hr)},"method":${jsonStr(st.method)},"message":${jsonStr(st.message)}}""",
        )
    }

    private fun copyExact(input: BufferedInputStream, dst: File, len: Long) {
        FileOutputStream(dst).use { out ->
            val buf = ByteArray(128 * 1024)
            var left = len
            while (left > 0L) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val n = input.read(buf, 0, want)
                if (n <= 0) throw IOException("Upload truncated")
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun sendJson(out: BufferedOutputStream, code: Int, json: String) =
        sendBytes(out, code, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun sendBytes(out: BufferedOutputStream, code: Int, mime: String, data: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Type: $mime\r\nContent-Length: ${data.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(data)
        out.flush()
    }

    private fun jsonStr(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append(String.format("\\u%04x", c.code)) else append(c)
            }
        }
        append('"')
    }

    companion object {
        private const val TAG = "W10M.Portal"
        const val DEFAULT_PORT = 8080
        private var instance: WebPortal? = null

        fun get(context: Context): WebPortal =
            instance ?: synchronized(this) { instance ?: WebPortal(context.applicationContext).also { instance = it } }

        private val HTML_PAGE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>WinDroid Device Portal</title>
<style>
:root{--bg:#0d0d0d;--card:#181818;--bd:#2c2c2c;--ac:#0078d7;--tx:#eee;--mut:#9a9a9a;--ok:#4ade80;--err:#ff6b6b}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--tx);font-family:system-ui,-apple-system,Segoe UI,sans-serif}
header{background:var(--card);border-bottom:1px solid var(--bd);padding:14px 18px;display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
h1{margin:0;font-size:18px}main{max-width:920px;margin:0 auto;padding:16px;display:grid;gap:16px}
.card{background:var(--card);border:1px solid var(--bd);border-radius:12px;padding:16px}
.tabs{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:12px}
button,.btn{background:var(--ac);color:#fff;border:0;border-radius:8px;padding:8px 14px;font-size:14px;cursor:pointer;text-decoration:none;display:inline-flex;align-items:center;gap:6px}
button.sec{background:#252525;color:var(--tx);border:1px solid var(--bd)}
button.sec.on{background:var(--ac);border-color:var(--ac);color:#fff}
button.danger{background:#3a1919;color:var(--err)}
.row{display:flex;align-items:center;justify-content:space-between;padding:10px 8px;border-bottom:1px solid #242424;gap:10px}
.row:last-child{border-bottom:0}.meta{color:var(--mut);font-size:12px}
.drop{border:2px dashed #3b3b3b;border-radius:10px;padding:18px;text-align:center;margin-bottom:12px;color:var(--mut)}
.drop.over{border-color:var(--ac);color:#fff}
pre{background:#000;color:var(--ok);padding:12px;border-radius:8px;max-height:260px;overflow:auto;font-size:11px;margin:8px 0 0}
select,input[type=text]{background:#101010;color:var(--tx);border:1px solid var(--bd);border-radius:8px;padding:8px 10px}
</style></head><body>
<header><h1>WinDroid Device Portal</h1><span id="status" class="meta">Connecting...</span></header>
<main>
<section class="card">
  <h2 style="margin:0 0 10px;font-size:16px">Install Windows App (APPX / APPXBUNDLE / MSIX / XAP / CER / ZIP)</h2>
  <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
    <input type="file" id="appFile" accept=".appx,.appxbundle,.msix,.msixbundle,.xap,.cer,.crt,.zip">
    <select id="appMode"><option value="auto">Auto (signed + unsigned fallback)</option><option value="loose">Developer Mode (bypass signature)</option></select>
    <button onclick="installApp()">Upload &amp; Install</button>
  </div>
  <div id="installOut" class="meta" style="margin-top:10px"></div>
</section>
<section class="card">
  <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;margin-bottom:10px">
    <h2 style="margin:0;font-size:16px">Windows Files (<span id="curDir">Downloads</span>)</h2>
    <div style="display:flex;gap:8px">
      <button class="sec" onclick="newFolder()">New Folder</button>
      <button class="sec" onclick="loadDir(curDir)">Refresh</button>
    </div>
  </div>
  <div id="folderTabs" class="tabs"></div>
  <div id="dropZone" class="drop">Drop files here or <input type="file" id="upFiles" multiple onchange="uploadFiles(this.files)"></div>
  <div id="fileList"></div>
</section>
<section class="card">
  <div style="display:flex;justify-content:space-between;align-items:center">
    <h2 style="margin:0;font-size:16px">Kernel Log</h2>
    <button class="sec" onclick="loadLog()">Refresh Log</button>
  </div>
  <pre id="logBox">(click Refresh Log)</pre>
</section>
</main>
<script>
let curDir='Downloads';
function fmtSize(n){if(n<1024)return n+' B';if(n<1048576)return (n/1024).toFixed(1)+' KB';return (n/1048576).toFixed(2)+' MB';}
async function init(){
  const r=await fetch('/api/info');const d=await r.json();
  document.getElementById('status').textContent=d.running?'Windows is running':'Windows is off (uploads & queued installs still work)';
  const tabs=document.getElementById('folderTabs');tabs.innerHTML='';
  (d.folders||['Downloads','Documents','Pictures','Videos','Music']).forEach(f=>{
    const b=document.createElement('button');b.className='sec'+(curDir===f?' on':'');b.textContent=f;
    b.onclick=()=>loadDir(f);tabs.appendChild(b);
  });
  loadDir(curDir);
}
async function loadDir(dir){
  curDir=dir;document.getElementById('curDir').textContent=dir||'Public';
  document.querySelectorAll('#folderTabs button').forEach(b=>b.classList.toggle('on',b.textContent===dir));
  const r=await fetch('/api/files?dir='+encodeURIComponent(dir));const d=await r.json();
  const box=document.getElementById('fileList');box.innerHTML='';
  if(dir.includes('/')){
    const up=dir.split('/').slice(0,-1).join('/');
    const row=document.createElement('div');row.className='row';
    row.innerHTML='<a href="#" style="color:#fff">.. (Parent folder)</a>';
    row.onclick=e=>{e.preventDefault();loadDir(up);};box.appendChild(row);
  }
  (d.items||[]).forEach(it=>{
    const row=document.createElement('div');row.className='row';
    const left=document.createElement('div');
    left.innerHTML=(it.dir?'📁 ':'📄 ')+'<strong>'+esc(it.name)+'</strong>'+(it.dir?'':' <span class="meta">('+fmtSize(it.size)+')</span>');
    if(it.dir){left.style.cursor='pointer';left.onclick=()=>loadDir(it.path);}
    const acts=document.createElement('div');acts.style.display='flex';acts.style.gap='6px';
    if(!it.dir){
      const dl=document.createElement('a');dl.className='btn';dl.textContent='Download';
      dl.href='/api/download?path='+encodeURIComponent(it.path);acts.appendChild(dl);
    }
    const del=document.createElement('button');del.className='danger';del.textContent='Delete';
    del.onclick=async()=>{if(!confirm('Delete '+it.name+'?'))return;await fetch('/api/files?path='+encodeURIComponent(it.path),{method:'DELETE'});loadDir(curDir);};
    acts.appendChild(del);row.appendChild(left);row.appendChild(acts);box.appendChild(row);
  });
  if(!(d.items||[]).length)box.innerHTML='<div class="meta" style="padding:12px">Folder is empty</div>';
}
async function uploadFiles(files){
  for(const f of files){
    document.getElementById('status').textContent='Uploading '+f.name+'...';
    await fetch('/api/upload?dir='+encodeURIComponent(curDir)+'&name='+encodeURIComponent(f.name),{method:'POST',body:f});
  }
  document.getElementById('upFiles').value='';init();
}
async function newFolder(){
  const n=prompt('New folder name:');if(!n)return;
  await fetch('/api/mkdir?dir='+encodeURIComponent(curDir)+'&name='+encodeURIComponent(n),{method:'POST'});
  loadDir(curDir);
}
async function installApp(){
  const inp=document.getElementById('appFile');const f=inp.files[0];const out=document.getElementById('installOut');
  if(!f){out.textContent='Please pick a package file first.';return;}
  out.textContent='Uploading '+f.name+'...';
  const mode=document.getElementById('appMode').value;
  const r=await fetch('/api/install?name='+encodeURIComponent(f.name)+'&mode='+encodeURIComponent(mode),{method:'POST',body:f});
  const d=await r.json();
  if(!d.ok){out.textContent='Failed: '+(d.error||'unknown');return;}
  out.textContent=d.windowsRunning?'Installing in Windows ('+d.jobId+')...':'Queued ('+d.jobId+'). Start Windows to complete install.';
  pollJob(d.jobId);
}
async function pollJob(id){
  const out=document.getElementById('installOut');
  for(let i=0;i<180;i++){
    await new Promise(r=>setTimeout(r,1000));
    const r=await fetch('/api/job?id='+encodeURIComponent(id));if(!r.ok)continue;
    const st=await r.json();
    out.textContent='['+st.state+'] '+st.step+(st.method?' ('+st.method+')':'')+': '+st.message+(st.hr&&st.hr!=='0x00000000'?' ['+st.hr+']':'');
    if(st.state==='done'||st.state==='error')return;
  }
}
async function loadLog(){const r=await fetch('/api/log');document.getElementById('logBox').textContent=await r.text();}
function esc(s){return s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
const dz=document.getElementById('dropZone');
dz.ondragover=e=>{e.preventDefault();dz.classList.add('over');};
dz.ondragleave=()=>dz.classList.remove('over');
dz.ondrop=e=>{e.preventDefault();dz.classList.remove('over');uploadFiles(e.dataTransfer.files);};
init();
</script></body></html>"""
    }
}
