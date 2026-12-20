param(
    [int]$Port = 18690,
    [string]$Model = '',
    [string]$Api = 'http://127.0.0.1:18181',
    [int]$Nctx = 32000,
    [string]$VitCompute = ''
)
# 记录本实例 PID：Windows App 重启时可据此清理残留 serve.ps1（HttpListener 端口归属 System，无法反查真实进程）。
try { $PID | Set-Content -Path (Join-Path $PSScriptRoot '.serve.pid') -Encoding ascii } catch { }
# Minimal local WebUI server for index.html.
# GET  /             -> index.html
# GET  /config.json  -> { model, api, nctx }
# GET  /api/netstatus -> { online: bool }  (network reachability, cached 30s)
# GET  /api/localip  -> { ips: [..], port, web_port }  (LAN IPs for the "地址" field)
# GET  /memory/soul  -> Memory\Soul.md
# GET  /api/image?name=<path or file name> -> image bytes (looked up in .\images, project root, Pictures, Desktop, Downloads, Documents)
# POST /api/tool     -> execute local tools requested by the LLM (web_search: see websearch.ps1)
# POST /api/chat/save -> append finished chat messages to the SQLite database (data\chats.db)
# GET  /api/chat/list -> list saved conversations
# GET  /api/chat/get?id=<conversation id> -> one conversation with its messages
# GET  /api/rag/search?q=<query>&k=5&book=<name> -> 24-histories RAG search (NPU query encoder, see rag\rag_server.py)
# GET  /skills       -> concatenated skills\*\SKILL.md (injected into the system prompt by index.html)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
. (Join-Path $PSScriptRoot 'websearch.ps1')   # multi-engine web_search (ported from Zagent)

# ---------- 网络连通性探测（供前端决定"联网优先 / 本地兜底"检索策略） ----------
# 用 TcpClient 对多个公共端点做短超时连接，任一成功即视为在线。比 Invoke-WebRequest
# 快得多（不下载页面），且不受代理/证书问题影响。结果缓存 30 秒，避免每次请求都探测。
$script:NetCache = $null
$script:NetCacheAt = [DateTime]::MinValue
function Test-NetOnline {
    $now = [DateTime]::UtcNow
    if ($null -ne $script:NetCache -and ($now - $script:NetCacheAt).TotalSeconds -lt 30) {
        return [bool]$script:NetCache
    }
    $targets = @(@('www.bing.com',443), @('www.baidu.com',443), @('223.5.5.5',53), @('1.1.1.1',53))
    $online = $false
    foreach ($t in $targets) {
        $client = $null
        try {
            $client = New-Object System.Net.Sockets.TcpClient
            $iar = $client.BeginConnect($t[0], [int]$t[1], $null, $null)
            if ($iar.AsyncWaitHandle.WaitOne(800)) {   # 每个端点最多等 0.8s
                try { $client.EndConnect($iar); $online = $true } catch { }
            }
        } catch { }
        finally { if ($client) { try { $client.Close() } catch { } } }
        if ($online) { break }
    }
    $script:NetCache = $online
    $script:NetCacheAt = $now
    return $online
}

# ---------- 本机 IPv4 地址（供 WebUI「设置 -> 地址」后面列出绝对地址） ----------
# 排除回环 127.* 与链路本地 169.254.*，保留物理网卡 / 虚拟网卡 / Tailscale 等真实地址。
# Get-NetIPAddress 在部分旧版 PowerShell 上不可用，失败时回退到 DNS 解析主机名。
function Get-LocalIpv4 {
    # 每项 = @{ ip = '10.5.41.130'; nic = 'WLAN' }，nic 用于前端标注该地址属于哪块网卡。
    $addrs = New-Object System.Collections.Generic.List[object]
    try {
        Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
            Where-Object { $_.IPAddress -ne '127.0.0.1' -and -not $_.IPAddress.StartsWith('169.254.') } |
            ForEach-Object { [void]$addrs.Add([pscustomobject]@{ ip = $_.IPAddress; nic = [string]$_.InterfaceAlias }) }
    } catch {
        try {
            [System.Net.Dns]::GetHostAddresses([System.Net.Dns]::GetHostName()) |
                Where-Object { $_.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork } |
                ForEach-Object {
                    $s = $_.ToString()
                    if ($s -ne '127.0.0.1' -and -not $s.StartsWith('169.254.')) {
                        [void]$addrs.Add([pscustomobject]@{ ip = $s; nic = '' })
                    }
                }
        } catch { }
    }
    # 返回普通数组：对 List[object] 用 @() 包装在 $ErrorActionPreference='Stop' 下会抛
    # "Argument types do not match"，故显式 ToArray()。
    return $addrs.ToArray()
}

# ---------- SQLite (Windows built-in winsqlite3.dll, no extra install) ----------
$dbDir  = Join-Path $root 'data'
$dbPath = Join-Path $dbDir 'chats.db'
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;
public static class LMSqlite {
    const string D = "winsqlite3.dll";
    [DllImport(D)] static extern int sqlite3_open_v2(byte[] file, out IntPtr db, int flags, IntPtr vfs);
    [DllImport(D)] static extern int sqlite3_close(IntPtr db);
    [DllImport(D)] static extern int sqlite3_busy_timeout(IntPtr db, int ms);
    [DllImport(D)] static extern int sqlite3_prepare_v2(IntPtr db, byte[] sql, int n, out IntPtr stmt, IntPtr tail);
    [DllImport(D)] static extern int sqlite3_step(IntPtr s);
    [DllImport(D)] static extern int sqlite3_finalize(IntPtr s);
    [DllImport(D)] static extern int sqlite3_bind_text(IntPtr s, int i, byte[] v, int n, IntPtr destructor);
    [DllImport(D)] static extern int sqlite3_bind_int64(IntPtr s, int i, long v);
    [DllImport(D)] static extern int sqlite3_bind_null(IntPtr s, int i);
    [DllImport(D)] static extern int sqlite3_column_count(IntPtr s);
    [DllImport(D)] static extern int sqlite3_column_type(IntPtr s, int i);
    [DllImport(D)] static extern long sqlite3_column_int64(IntPtr s, int i);
    [DllImport(D)] static extern IntPtr sqlite3_column_text(IntPtr s, int i);
    [DllImport(D)] static extern int sqlite3_column_bytes(IntPtr s, int i);
    [DllImport(D)] static extern IntPtr sqlite3_column_name(IntPtr s, int i);
    [DllImport(D)] static extern IntPtr sqlite3_errmsg(IntPtr db);

    static readonly IntPtr TRANSIENT = new IntPtr(-1);
    static byte[] Z(string s) { return Encoding.UTF8.GetBytes((s ?? "") + "\0"); }
    static string Utf8(IntPtr p, int n) {
        if (p == IntPtr.Zero || n <= 0) return "";
        byte[] b = new byte[n]; Marshal.Copy(p, b, 0, n); return Encoding.UTF8.GetString(b);
    }
    static Exception Err(IntPtr db, string what) {
        return new Exception(what + ": " + Marshal.PtrToStringAnsi(sqlite3_errmsg(db)));
    }
    public static IntPtr Open(string path) {
        IntPtr db;
        // SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE
        int rc = sqlite3_open_v2(Z(path), out db, 0x2 | 0x4, IntPtr.Zero);
        if (rc != 0) { var e = Err(db, "sqlite open"); sqlite3_close(db); throw e; }
        sqlite3_busy_timeout(db, 5000);
        return db;
    }
    public static void Close(IntPtr db) { if (db != IntPtr.Zero) sqlite3_close(db); }
    // Runs one statement with positional ? parameters (string / null / integer). Returns result rows.
    public static List<Dictionary<string, object>> Exec(IntPtr db, string sql, object[] args) {
        IntPtr st;
        byte[] q = Z(sql);
        if (sqlite3_prepare_v2(db, q, -1, out st, IntPtr.Zero) != 0) throw Err(db, "sqlite prepare");
        try {
            if (args != null) for (int i = 0; i < args.Length; i++) {
                object a = args[i]; int rc;
                if (a == null) rc = sqlite3_bind_null(st, i + 1);
                else if (a is string) { byte[] b = Encoding.UTF8.GetBytes((string)a); rc = sqlite3_bind_text(st, i + 1, b, b.Length, TRANSIENT); }
                else rc = sqlite3_bind_int64(st, i + 1, Convert.ToInt64(a));
                if (rc != 0) throw Err(db, "sqlite bind");
            }
            var rows = new List<Dictionary<string, object>>();
            while (true) {
                int rc = sqlite3_step(st);
                if (rc == 101) break;                       // SQLITE_DONE
                if (rc != 100) throw Err(db, "sqlite step"); // SQLITE_ROW = 100
                var row = new Dictionary<string, object>();
                int n = sqlite3_column_count(st);
                for (int c = 0; c < n; c++) {
                    string name = Marshal.PtrToStringAnsi(sqlite3_column_name(st, c));
                    int t = sqlite3_column_type(st, c);
                    if (t == 5) row[name] = null;
                    else if (t == 1) row[name] = sqlite3_column_int64(st, c);
                    else row[name] = Utf8(sqlite3_column_text(st, c), sqlite3_column_bytes(st, c));
                }
                rows.Add(row);
            }
            return rows;
        } finally { sqlite3_finalize(st); }
    }
}
'@

function Open-ChatDb {
    if (-not (Test-Path -LiteralPath $dbDir)) { New-Item -ItemType Directory -Path $dbDir -Force | Out-Null }
    $db = [LMSqlite]::Open($dbPath)
    try {
        [void][LMSqlite]::Exec($db, 'PRAGMA foreign_keys = ON', $null)
        [void][LMSqlite]::Exec($db, 'CREATE TABLE IF NOT EXISTS conversations (id TEXT PRIMARY KEY, title TEXT NOT NULL DEFAULT '''', model TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)', $null)
        [void][LMSqlite]::Exec($db, 'CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY AUTOINCREMENT, conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE, role TEXT NOT NULL, content TEXT NOT NULL DEFAULT '''', thinking TEXT, image TEXT, tool_calls TEXT, stats TEXT, created_at TEXT NOT NULL)', $null)
        [void][LMSqlite]::Exec($db, 'CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)', $null)
        [void][LMSqlite]::Exec($db, 'CREATE INDEX IF NOT EXISTS idx_conversations_updated ON conversations(updated_at DESC)', $null)
    } catch { [LMSqlite]::Close($db); throw }
    return $db
}

function Convert-DbRows($Rows) {
    $out = New-Object System.Collections.Generic.List[object]
    foreach ($r in $Rows) {
        $o = [ordered]@{}
        foreach ($k in $r.Keys) { $o[$k] = $r[$k] }
        $out.Add([pscustomobject]$o)
    }
    return ,$out.ToArray()
}

# Append the messages of one finished exchange to a conversation (created on first save).
function Save-ChatMessages($Payload) {
    $cid = [string]$Payload.conversation_id
    if ([string]::IsNullOrWhiteSpace($cid)) { throw "chat/save: 'conversation_id' is required" }
    $msgs = @($Payload.messages)
    if ($msgs.Count -eq 0) { throw "chat/save: 'messages' must not be empty" }
    $now = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
    $title = [string]$Payload.title
    $model = [string]$Payload.model
    $db = Open-ChatDb
    try {
        [void][LMSqlite]::Exec($db, 'BEGIN IMMEDIATE', $null)
        try {
            [void][LMSqlite]::Exec($db, 'INSERT OR IGNORE INTO conversations (id, title, model, created_at, updated_at) VALUES (?, ?, ?, ?, ?)', [object[]]@($cid, $title, $model, $now, $now))
            [void][LMSqlite]::Exec($db, 'UPDATE conversations SET updated_at = ?, model = ? WHERE id = ?', [object[]]@($now, $model, $cid))
            foreach ($m in $msgs) {
                $img = if ($m.image) { [string]$m.image } else { $null }
                $thk = if ($m.thinking) { [string]$m.thinking } else { $null }
                $tcl = if ($m.tool_calls) { [string]$m.tool_calls } else { $null }
                $sts = if ($m.stats) { [string]$m.stats } else { $null }
                [void][LMSqlite]::Exec($db, 'INSERT INTO messages (conversation_id, role, content, thinking, image, tool_calls, stats, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)', [object[]]@($cid, [string]$m.role, [string]$m.content, $thk, $img, $tcl, $sts, $now))
            }
            [void][LMSqlite]::Exec($db, 'COMMIT', $null)
        } catch {
            try { [void][LMSqlite]::Exec($db, 'ROLLBACK', $null) } catch {}
            throw
        }
    } finally { [LMSqlite]::Close($db) }
    return @{ saved = $msgs.Count; conversation_id = $cid }
}

function Get-ChatList {
    $db = Open-ChatDb
    try {
        $rows = [LMSqlite]::Exec($db, 'SELECT c.id, c.title, c.model, c.created_at, c.updated_at, (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id) AS message_count FROM conversations c ORDER BY c.updated_at DESC LIMIT 200', $null)
        return ,(Convert-DbRows $rows)
    } finally { [LMSqlite]::Close($db) }
}

function Get-ChatById([string]$Id) {
    $db = Open-ChatDb
    try {
        $conv = [LMSqlite]::Exec($db, 'SELECT id, title, model, created_at, updated_at FROM conversations WHERE id = ?', [object[]]@($Id))
        if ($conv.Count -eq 0) { throw "chat/get: conversation not found: $Id" }
        $rows = [LMSqlite]::Exec($db, 'SELECT id, role, content, thinking, image, tool_calls, stats, created_at FROM messages WHERE conversation_id = ? ORDER BY id', [object[]]@($Id))
        return @{ conversation = (Convert-DbRows $conv)[0]; messages = (Convert-DbRows $rows) }
    } finally { [LMSqlite]::Close($db) }
}

function Limit-Text([string]$Text, [int]$MaxBytes = 51200) {
    if ($null -eq $Text) { return '' }
    $enc = [Text.Encoding]::UTF8
    $bytes = $enc.GetBytes($Text)
    if ($bytes.Length -le $MaxBytes) { return $Text }
    $trimmed = $enc.GetString($bytes, 0, $MaxBytes)
    return $trimmed + "`n...[output truncated at $MaxBytes bytes]"
}

function Get-SkipDir([IO.DirectoryInfo]$Dir) {
    $skip = @('.venv','venv','env','.env','__pycache__','.mypy_cache','.pytest_cache','.ruff_cache','build','dist','node_modules','.next','.nuxt','.svelte-kit','.git','.hg','.svn','.idea','.vscode')
    if ($skip -contains $Dir.Name) { return $true }
    if ($Dir.Name.EndsWith('.egg-info')) { return $true }
    if (Test-Path (Join-Path $Dir.FullName 'pyvenv.cfg')) { return $true }
    return $false
}

function Get-FilesFiltered([string]$StartPath) {
    $start = Get-Item -LiteralPath $StartPath -ErrorAction Stop
    if ($start -is [IO.FileInfo]) { return @($start) }
    $results = New-Object System.Collections.Generic.List[IO.FileInfo]
    $stack = New-Object System.Collections.Generic.Stack[IO.DirectoryInfo]
    $stack.Push($start)
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        if (Get-SkipDir $dir) { continue }
        try {
            foreach ($f in [IO.Directory]::EnumerateFiles($dir.FullName)) { $results.Add([IO.FileInfo]$f) }
            foreach ($d in [IO.Directory]::EnumerateDirectories($dir.FullName)) {
                $di = [IO.DirectoryInfo]$d
                if (-not (Get-SkipDir $di)) { $stack.Push($di) }
            }
        } catch { }
    }
    return $results.ToArray()
}

# ---------- Image by file name ----------
# Resolves a path or bare file name to an existing image file. Search order for relative names:
# <root>\images, <root>, Pictures, Desktop, Downloads, Documents. Only image extensions are served.
$script:ImageExt = @('.png', '.jpg', '.jpeg', '.webp', '.bmp', '.gif')
function Resolve-ImageFile([string]$Name) {
    if ([string]::IsNullOrWhiteSpace($Name)) { return $null }
    $n = $Name.Trim().Trim('"', "'")
    if ($script:ImageExt -notcontains [IO.Path]::GetExtension($n).ToLowerInvariant()) { return $null }
    $cands = @()
    if ([IO.Path]::IsPathRooted($n)) { $cands += $n }
    else {
        $rel = $n -replace '/', '\'
        if ($rel -match '(^|\\)\.\.(\\|$)') { return $null }   # no parent-dir escapes for relative names
        foreach ($d in @((Join-Path $root 'images'), $root,
                         [Environment]::GetFolderPath('MyPictures'), [Environment]::GetFolderPath('Desktop'),
                         (Join-Path $env:USERPROFILE 'Downloads'), [Environment]::GetFolderPath('MyDocuments'))) {
            if ($d) { $cands += (Join-Path $d $rel) }
        }
    }
    foreach ($c in $cands) {
        try { if (Test-Path -LiteralPath $c -PathType Leaf) { return (Resolve-Path -LiteralPath $c).ProviderPath } } catch {}
    }
    return $null
}

# ---------- RAG (resident Python service + repo-local CLI via exec) ----------
# rag\rag_server.py loads the QNN context once (~3 s) and then answers in ~40 ms; it is started on first use.
$script:RagPort = 18691
$script:RagPy = $null
$script:RagPyBackend = ''
function Test-RagPython([string]$Py, [string]$Backend) {
    if (-not $Py -or -not (Test-Path -LiteralPath $Py -PathType Leaf)) { return $false }
    $mods = @('numpy', 'tokenizers')
    if ($Backend -ne 'cpu') { $mods += 'qai_appbuilder' }
    try {
        $null = & $Py -c ("import " + ($mods -join ',')) 2>$null
        return ($LASTEXITCODE -eq 0)
    } catch { return $false }
}
function Get-RagPython([string]$Backend = '') {
    if (-not $Backend) { $Backend = if ($env:RAG_BACKEND) { $env:RAG_BACKEND } else { 'npu' } }
    if ($script:RagPy -and $script:RagPyBackend -eq $Backend) { return $script:RagPy }
    $cands = @(
        (Join-Path $env:LOCALAPPDATA 'QAIModelBuilder\envs\.venv_arm64_313\Scripts\python.exe'),
        (Join-Path $env:LOCALAPPDATA 'QAIModelBuilder\envs\.venv_arm64_310\Scripts\python.exe'),
        'D:\.venvx64\Scripts\python.exe',
        'D:\.venv\Scripts\python.exe'
    )
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd) { $cands += $cmd.Source }
    foreach ($c in $cands) {
        if (Test-RagPython $c $Backend) { $script:RagPy = $c; $script:RagPyBackend = $Backend; return $c }
    }
    $need = if ($Backend -eq 'cpu') { 'numpy + tokenizers' } else { 'numpy + tokenizers + qai_appbuilder' }
    throw "rag: no Python with $need found (checked: $($cands -join ', '))"
}
function Test-RagUp {
    try { $r = Invoke-RestMethod -Uri "http://127.0.0.1:$($script:RagPort)/health" -TimeoutSec 2; return [bool]$r.ok } catch { return $false }
}
function Start-RagServer {
    if (Test-RagUp) { return }
    if (-not (Test-Path (Join-Path $root 'data\ershisi\ershisi.db'))) { throw 'rag: data\ershisi\ershisi.db is missing; run rag\build_ershisi.py first' }
    $py = Get-RagPython
    $script = Join-Path $root 'rag\rag_server.py'
    $backend = if ($env:RAG_BACKEND) { $env:RAG_BACKEND } else { 'npu' }
    $log = Join-Path $root 'logs\rag_server.log'
    New-Item -ItemType Directory -Force -Path (Split-Path $log) | Out-Null
    $env:PYTHONIOENCODING = 'utf-8'; $env:PYTHONWARNINGS = 'ignore'
    Start-Process -FilePath $py -ArgumentList @("`"$script`"", '--port', $script:RagPort, '--backend', $backend) -WindowStyle Hidden `
        -RedirectStandardOutput $log -RedirectStandardError ("$log.err") | Out-Null
    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt 90) { Start-Sleep -Milliseconds 500; if (Test-RagUp) { return } }
    throw "rag: server did not become ready within 90 s (see $log)"
}
function Invoke-RagSearch([string]$Query, [int]$K = 5, [string]$Book = '', [string]$Data = '', [string]$Db = '') {
    Start-RagServer
    $u = "http://127.0.0.1:$($script:RagPort)/search?q=$([uri]::EscapeDataString($Query))&k=$K"
    if ($Book) { $u += "&book=$([uri]::EscapeDataString($Book))" }
    if ($Data) { $u += "&data=$([uri]::EscapeDataString($Data))" }
    if ($Db)   { $u += "&db=$([uri]::EscapeDataString($Db))" }
    $raw = (Invoke-WebRequest -Uri $u -UseBasicParsing -TimeoutSec 60).RawContentStream
    return [Text.Encoding]::UTF8.GetString($raw.ToArray())
}
function Format-RagResult([string]$Json) {
    # Chinese labels built from code points: serve.ps1 has no UTF-8 BOM, PowerShell 5.1 would read literals as ANSI.
    $HEAD = -join ([char]0x3010,[char]0x68C0,[char]0x7D22,[char]0x3011)
    $TIAO = [string][char]0x6761
    $LQ = [string][char]0x300A; $RQ = [string][char]0x300B
    $KW = -join ([char]0x5173,[char]0x952E,[char]0x8BCD,[char]0x547D,[char]0x4E2D)
    $o = $Json | ConvertFrom-Json
    $sb = New-Object Text.StringBuilder
    [void]$sb.AppendLine("$HEAD backend=$($o.backend) $($o.ms) ms, $(@($o.results).Count) $TIAO")
    $i = 0
    foreach ($r in $o.results) {
        $i++
        [void]$sb.AppendLine("[$i] $LQ$($r.book)$RQ$($r.section)  (cos=$([math]::Round($r.cos,3))$(if($r.keyword_hit){", $KW"}))")
        [void]$sb.AppendLine($r.text)
        [void]$sb.AppendLine('')
    }
    return $sb.ToString().TrimEnd()
}

function Get-SkillsText {
    $dir = Join-Path $root 'skills'
    if (-not (Test-Path $dir)) { return '' }
    $parts = foreach ($f in Get-ChildItem $dir -Recurse -Filter SKILL.md | Sort-Object FullName) {
        $t = [IO.File]::ReadAllText($f.FullName, [Text.Encoding]::UTF8)
        $t = [regex]::Replace($t, '^---[\s\S]*?---\s*', '')   # drop YAML front matter
        $t.Trim()
    }
    return ($parts -join "`n`n")
}

function Invoke-LMTool([string]$Name, $ArgsObj) {
    if ($null -eq $ArgsObj) { $ArgsObj = [pscustomobject]@{} }
    switch ($Name) {
        'history_search' {
            $query = [string]$ArgsObj.query
            if ([string]::IsNullOrWhiteSpace($query)) { throw "history_search: 'query' argument is required" }
            $k = 5
            if ($ArgsObj.PSObject.Properties.Name -contains 'k' -and $ArgsObj.k) { $k = [Math]::Min([Math]::Max([int]$ArgsObj.k, 1), 10) }
            $book = ''
            if ($ArgsObj.PSObject.Properties.Name -contains 'book' -and $ArgsObj.book) { $book = [string]$ArgsObj.book }
            $data = ''
            if ($ArgsObj.PSObject.Properties.Name -contains 'data' -and $ArgsObj.data) { $data = [string]$ArgsObj.data }
            $db = ''
            if ($ArgsObj.PSObject.Properties.Name -contains 'db' -and $ArgsObj.db) { $db = [string]$ArgsObj.db }
            return Format-RagResult (Invoke-RagSearch $query $k $book $data $db)
        }
        'get_current_time' {
            return (@{ now = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss zzz'); timezone = [TimeZoneInfo]::Local.Id } | ConvertTo-Json -Compress)
        }
        'calculator' {
            $expr = [string]$ArgsObj.expression
            if ([string]::IsNullOrWhiteSpace($expr)) { throw "calculator: 'expression' argument is required" }
            if ($expr -notmatch '^[0-9+\-*/%().\s]+$') { throw 'calculator: expression contains unsupported characters' }
            $val = Invoke-Expression $expr
            return (@{ expression = $expr; result = $val } | ConvertTo-Json -Compress)
        }
        'read' {
            $path = [string]$ArgsObj.path
            if ([string]::IsNullOrWhiteSpace($path)) { throw "read: 'path' argument is required" }
            if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "read: file not found: $path" }
            $offset = 1
            if ($ArgsObj.PSObject.Properties.Name -contains 'offset' -and $ArgsObj.offset) { $offset = [Math]::Max(1, [int]$ArgsObj.offset) }
            $limit = $null
            if ($ArgsObj.PSObject.Properties.Name -contains 'limit' -and $ArgsObj.limit) { $limit = [Math]::Max(1, [int]$ArgsObj.limit) }
            $lines = [IO.File]::ReadAllLines($path, [Text.Encoding]::UTF8)
            if ($offset -gt $lines.Length) { return "(file has $($lines.Length) lines; offset $offset is beyond end of file)" }
            $count = $lines.Length - $offset + 1
            if ($null -ne $limit) { $count = [Math]::Min($count, $limit) }
            $count = [Math]::Min($count, 2000)
            $selected = $lines[($offset-1)..($offset+$count-2)]
            $ext = [IO.Path]::GetExtension($path).ToLowerInvariant()
            $codeExt = @('.py','.js','.ts','.jsx','.tsx','.cpp','.c','.h','.hpp','.java','.cs','.go','.rs','.rb','.php','.swift','.kt','.sh','.bat','.ps1','.lua','.r','.m','.scala','.dart')
            if ($codeExt -contains $ext) {
                $numbered = for ($i = 0; $i -lt $selected.Count; $i++) { "{0}`t{1}" -f ($offset + $i), $selected[$i] }
                return Limit-Text ($numbered -join "`n")
            }
            return Limit-Text ($selected -join "`n")
        }
        'write' {
            $path = [string]$ArgsObj.path
            if ([string]::IsNullOrWhiteSpace($path)) { throw "write: 'path' argument is required" }
            $content = [string]$ArgsObj.content
            $parent = Split-Path -Parent $path
            if ($parent) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
            [IO.File]::WriteAllText($path, $content, [Text.UTF8Encoding]::new($false))
            return "Successfully wrote $([Text.Encoding]::UTF8.GetByteCount($content)) bytes to $path"
        }
        'edit' {
            $path = [string]$ArgsObj.path
            if ([string]::IsNullOrWhiteSpace($path)) { throw "edit: 'path' argument is required" }
            if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "edit: file not found: $path" }
            $edits = @($ArgsObj.edits)
            if ($edits.Count -eq 0) { throw "edit: 'edits' list is required and must not be empty" }
            $content = [IO.File]::ReadAllText($path, [Text.Encoding]::UTF8)
            $applied = 0
            foreach ($e in $edits) {
                $old = [string]$e.oldText; $new = [string]$e.newText
                if ([string]::IsNullOrEmpty($old)) { throw 'edit: oldText is empty' }
                $count = ([regex]::Matches($content, [regex]::Escape($old))).Count
                if ($count -eq 0) { throw "edit: oldText not found in file: $($old.Substring(0, [Math]::Min(120, $old.Length)))" }
                if ($count -gt 1) { throw "edit: oldText matches $count locations; must be unique" }
                $content = $content.Replace($old, $new)
                $applied++
            }
            [IO.File]::WriteAllText($path, $content, [Text.UTF8Encoding]::new($false))
            return "Successfully applied $applied edit(s) to $path"
        }
        'exec' {
            $command = [string]$ArgsObj.command
            if ([string]::IsNullOrWhiteSpace($command)) { throw "exec: 'command' argument is required" }
            $timeoutSec = 0
            if ($ArgsObj.PSObject.Properties.Name -contains 'timeout' -and $ArgsObj.timeout) { $timeoutSec = [int]$ArgsObj.timeout }
            # Repo-local RAG CLI must use the verified project Python, not whatever `python` is on PATH.
            if ($command -match '^\s*(?:python(?:\.exe)?|py(?:\s+-[0-9.]+)?)\s+(?<rest>.*)$') {
                $rest = $Matches['rest']
                if ($rest -match 'rag[\\/][^\s"'']+\.py') {
                    $ragBackend = if ($command -match '--backend[=\s]+cpu') { 'cpu' } else { 'npu' }
                    $py = Get-RagPython $ragBackend
                    $command = '"' + $py + '" ' + $rest
                }
            }
            $psi = [Diagnostics.ProcessStartInfo]::new()
            $psi.FileName = $env:ComSpec
            $psi.Arguments = "/d /s /c `"$command`""
            $psi.WorkingDirectory = $root
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true
            $psi.StandardOutputEncoding = [Text.Encoding]::UTF8
            $psi.StandardErrorEncoding = [Text.Encoding]::UTF8
            $p = [Diagnostics.Process]::Start($psi)
            if ($timeoutSec -gt 0) {
                if (-not $p.WaitForExit($timeoutSec * 1000)) {
                    try { $p.Kill($true) } catch { try { $p.Kill() } catch {} }
                    throw "exec: command timed out after ${timeoutSec}s: $($command.Substring(0, [Math]::Min(120, $command.Length)))"
                }
            } else { $p.WaitForExit() }
            $stdout = $p.StandardOutput.ReadToEnd().TrimEnd()
            $stderr = $p.StandardError.ReadToEnd().TrimEnd()
            $parts = @()
            if ($stdout) { $parts += $stdout }
            if ($stderr) { $parts += "[stderr]`n$stderr" }
            if ($p.ExitCode -ne 0) { $parts += "[exit code: $($p.ExitCode)]" }
            if ($parts.Count -eq 0) { return '(no output)' }
            return Limit-Text ($parts -join "`n")
        }
        'glob' {
            $pattern = [string]$ArgsObj.pattern
            if ([string]::IsNullOrWhiteSpace($pattern)) { throw "glob: 'pattern' argument is required" }
            $cwd = [string]$ArgsObj.cwd
            if ([string]::IsNullOrWhiteSpace($cwd)) { $cwd = $root }
            if (-not (Test-Path -LiteralPath $cwd -PathType Container)) { throw "glob: directory not found: $cwd" }
            $rootInfo = Get-Item -LiteralPath $cwd
            $rootFull = $rootInfo.FullName.TrimEnd('\')
            $files = Get-FilesFiltered $rootFull
            $normPattern = $pattern.Replace('\','/')
            $matches = New-Object System.Collections.Generic.List[string]
            foreach ($f in $files) {
                $rel = $f.FullName.Substring($rootFull.Length).TrimStart('\').Replace('\','/')
                if ($rel -like $normPattern -or $f.Name -like ($normPattern.Split('/')[-1])) { $matches.Add($f.FullName) }
                if ($matches.Count -ge 500) { break }
            }
            if ($matches.Count -eq 0) { return "(no files matched pattern: $pattern)" }
            return ($matches -join "`n") + "`n($($matches.Count) file(s) matched)"
        }
        'grep' {
            $pattern = [string]$ArgsObj.pattern
            if ([string]::IsNullOrWhiteSpace($pattern)) { throw "grep: 'pattern' argument is required" }
            $path = [string]$ArgsObj.path
            if ([string]::IsNullOrWhiteSpace($path)) { $path = $root }
            if (-not (Test-Path -LiteralPath $path)) { throw "grep: path not found: $path" }
            $include = [string]$ArgsObj.include
            $ignore = [bool]($ArgsObj.ignoreCase)
            $context = 0
            if ($ArgsObj.PSObject.Properties.Name -contains 'contextLines' -and $ArgsObj.contextLines) { $context = [Math]::Max(0, [int]$ArgsObj.contextLines) }
            $opts = if ($ignore) { [Text.RegularExpressions.RegexOptions]::IgnoreCase } else { [Text.RegularExpressions.RegexOptions]::None }
            $rx = [regex]::new($pattern, $opts)
            $files = Get-FilesFiltered $path
            if ($include) { $files = @($files | Where-Object { $_.Name -like $include }) }
            $out = New-Object System.Collections.Generic.List[string]
            $matchCount = 0; $fileCount = 0
            foreach ($f in $files) {
                try { $lines = [IO.File]::ReadAllLines($f.FullName, [Text.Encoding]::UTF8) } catch { continue }
                $idxs = New-Object System.Collections.Generic.HashSet[int]
                for ($i=0; $i -lt $lines.Length; $i++) { if ($rx.IsMatch($lines[$i])) { [void]$idxs.Add($i) } }
                if ($idxs.Count -eq 0) { continue }
                $fileCount++
                $ctxIdxs = New-Object System.Collections.Generic.HashSet[int]
                foreach ($idx in $idxs) { for ($j=[Math]::Max(0,$idx-$context); $j -le [Math]::Min($lines.Length-1,$idx+$context); $j++) { [void]$ctxIdxs.Add($j) } }
                foreach ($idx in ($ctxIdxs | Sort-Object)) {
                    $prefix = if ($idxs.Contains($idx)) { '>' } else { ' ' }
                    if ($idxs.Contains($idx)) { $matchCount++ }
                    $out.Add("$prefix $($f.FullName):$($idx+1):$($lines[$idx])")
                    if ([Text.Encoding]::UTF8.GetByteCount(($out -join "`n")) -gt 51200) { break }
                }
                if ([Text.Encoding]::UTF8.GetByteCount(($out -join "`n")) -gt 51200) { break }
            }
            if ($out.Count -eq 0) { return "(no matches found for pattern: '$pattern')" }
            return (Limit-Text ($out -join "`n")) + "`n`n($matchCount match(es) in $fileCount file(s))"
        }
        'webfetch' {
            $url = [string]$ArgsObj.url
            if ([string]::IsNullOrWhiteSpace($url)) { throw "webfetch: 'url' argument is required" }
            if ($url -notmatch '^https?://') { throw 'webfetch: url must start with http:// or https://' }
            $max = 20000
            if ($ArgsObj.PSObject.Properties.Name -contains 'maxChars' -and $ArgsObj.maxChars) { $max = [int]$ArgsObj.maxChars }
            $resp = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 30
            $txt = [string]$resp.Content
            if ($txt -match '<html|<!doctype') {
                $txt = [regex]::Replace($txt, '<script[\s\S]*?</script>', '', 'IgnoreCase')
                $txt = [regex]::Replace($txt, '<style[\s\S]*?</style>', '', 'IgnoreCase')
                $txt = [regex]::Replace($txt, '<[^>]+>', ' ')
                $txt = [Net.WebUtility]::HtmlDecode($txt)
                $txt = [regex]::Replace($txt, '[ \t]{2,}', ' ')
                $txt = [regex]::Replace($txt, "(`r?`n\s*){3,}", "`n`n")
            }
            if ($txt.Length -gt $max) { $txt = $txt.Substring(0,$max) + "`n`n...[content truncated at $max chars]" }
            return $txt.Trim()
        }
        'web_search' {
            $query = [string]$ArgsObj.query
            if ([string]::IsNullOrWhiteSpace($query)) { throw "web_search: 'query' argument is required" }
            $count = 5
            if ($ArgsObj.PSObject.Properties.Name -contains 'count' -and $ArgsObj.count) { $count = [Math]::Min([Math]::Max([int]$ArgsObj.count, 1), 10) }
            $provider = ''
            if ($ArgsObj.PSObject.Properties.Name -contains 'provider' -and $ArgsObj.provider) { $provider = [string]$ArgsObj.provider }
            return Invoke-WebSearch $query $count $provider
        }
        default { throw "Unknown tool: '$Name'. Available tools: read, write, edit, exec, webfetch, web_search, glob, grep, get_current_time, calculator, history_search" }
    }
}

$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://127.0.0.1:$Port/")
try { $listener.Start() } catch {
    Write-Host "Cannot listen on 127.0.0.1:$Port - $($_.Exception.Message)" -ForegroundColor Red
    Start-Sleep -Seconds 10
    exit 1
}
$config = @{ model = $Model; api = $Api; nctx = $Nctx; vit_compute = $VitCompute } | ConvertTo-Json -Compress
# config.json on disk is the single source of truth: the Windows app rewrites it when the
# user changes the model / knowledge-base databases, so /config.json must re-read it live.
function Get-LiveConfig {
    try {
        $p = Join-Path $root 'config.json'
        if (Test-Path $p) { return [IO.File]::ReadAllText($p, [Text.Encoding]::UTF8) }
    } catch { }
    return $config
}
Write-Host "WebUI: http://127.0.0.1:$Port/   (model: $Model, api: $Api)"
try { [LMSqlite]::Close((Open-ChatDb)); Write-Host "Chat history DB: $dbPath" }
catch { Write-Host "Chat history DB unavailable ($($_.Exception.Message)); chats will not be saved." -ForegroundColor Yellow }
Write-Host "Close this window to stop the WebUI."

while ($listener.IsListening) {
    $ctx = $listener.GetContext()
    $res = $ctx.Response
    try {
        $path = $ctx.Request.Url.AbsolutePath
        if ($path -eq '/config.json') {
            $bytes = [Text.Encoding]::UTF8.GetBytes((Get-LiveConfig))
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/image' -and $ctx.Request.HttpMethod -eq 'GET') {
            # GET /api/image?name=<path or file name> -> raw image bytes (404 if not found / not an image)
            $file = Resolve-ImageFile ([string]$ctx.Request.QueryString['name'])
            if ($file) {
                $bytes = [IO.File]::ReadAllBytes($file)
                $res.ContentType = switch ([IO.Path]::GetExtension($file).ToLowerInvariant()) {
                    '.png' { 'image/png' } '.webp' { 'image/webp' } '.bmp' { 'image/bmp' } '.gif' { 'image/gif' } default { 'image/jpeg' }
                }
            } else {
                $res.StatusCode = 404
                $bytes = [Text.Encoding]::UTF8.GetBytes('Image not found')
            }
        } elseif ($path -eq '/skills') {
            # Skills (skills\*\SKILL.md) are re-read on every request so edits apply without a restart.
            $bytes = [Text.Encoding]::UTF8.GetBytes((Get-SkillsText))
            $res.ContentType = 'text/plain; charset=utf-8'
        } elseif ($path -eq '/api/rag/warmup' -and $ctx.Request.HttpMethod -eq 'GET') {
            # Used by Start.bat: bring the NPU search service up and run one query so the first real search is instant.
            # No index on this machine (data\ is git-ignored) -> report rag=disabled instead of failing the launch.
            if (-not (Test-Path (Join-Path $root 'data\ershisi\ershisi.db'))) {
                $out = '{"ok":true,"rag":"disabled"}'
            } else {
                $j = (Invoke-RagSearch 'warmup' 1 '') | ConvertFrom-Json
                $out = @{ ok = $true; rag = 'ready'; backend = $j.backend; ms = $j.ms } | ConvertTo-Json -Compress
            }
            $bytes = [Text.Encoding]::UTF8.GetBytes($out)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/rag/search' -and $ctx.Request.HttpMethod -eq 'GET') {
            # HttpListener decodes QueryString with the ANSI code page; parse RawUrl as UTF-8 ourselves.
            $rq = @{}
            $rawq = $ctx.Request.RawUrl; $qi = $rawq.IndexOf('?')
            if ($qi -ge 0) { foreach ($pair in $rawq.Substring($qi + 1).Split('&')) { $kv = $pair.Split('=', 2); if ($kv.Count -eq 2) { $rq[$kv[0]] = [uri]::UnescapeDataString($kv[1].Replace('+', ' ')) } } }
            $kk = 5; if ($rq['k']) { $kk = [Math]::Min([Math]::Max([int]$rq['k'], 1), 10) }
            $bytes = [Text.Encoding]::UTF8.GetBytes((Invoke-RagSearch ([string]$rq['q']) $kk ([string]$rq['book'])))
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/memory/soul') {
            # Long-term memory: re-read on every request so edits to Memory\Soul.md apply without a restart.
            $soul = Join-Path (Join-Path $root 'Memory') 'Soul.md'
            $bytes = if (Test-Path $soul) { [IO.File]::ReadAllBytes($soul) } else { [byte[]]@() }
            $res.ContentType = 'text/plain; charset=utf-8'
        } elseif ($path -eq '/memory/memory') {
            # Long-term memory: Memory\memory.md is injected into every request together with Soul.md.
            $mem = Join-Path (Join-Path $root 'Memory') 'memory.md'
            $bytes = if (Test-Path $mem) { [IO.File]::ReadAllBytes($mem) } else { [byte[]]@() }
            $res.ContentType = 'text/plain; charset=utf-8'
        } elseif ($path -eq '/api/memory/worklog' -and $ctx.Request.HttpMethod -eq 'POST') {
            # Work log: append one line per user instruction / assistant reply under Memory\worklog\.
            $reader = [IO.StreamReader]::new($ctx.Request.InputStream, [Text.Encoding]::UTF8, $true)
            $payload = $reader.ReadToEnd() | ConvertFrom-Json
            $role = ([string]$payload.role).Replace("`r", ' ').Replace("`n", ' ').Trim()
            if ($role.Length -gt 20) { $role = $role.Substring(0, 20) }
            if ([string]::IsNullOrWhiteSpace($role)) { $role = '记录' }
            $content = ([string]$payload.content).Replace("`r", ' ').Replace("`n", ' ').Trim()
            if ($content.Length -gt 4000) { $content = $content.Substring(0, 4000) }
            if ($content.Length -gt 0) {
                $dir = Join-Path (Join-Path $root 'Memory') 'worklog'
                if (-not (Test-Path $dir)) { [void](New-Item -ItemType Directory -Path $dir -Force) }
                $day = Get-Date -Format 'yyyy-MM-dd'
                $file = Join-Path $dir ($day + '.md')
                if (-not (Test-Path $file)) {
                    [IO.File]::WriteAllText($file, "# 工作日志 $day`r`n`r`n", [Text.Encoding]::UTF8)
                }
                $line = "- [$([DateTime]::Now.ToString('HH:mm:ss'))] ${role}: $content`r`n`r`n"
                [IO.File]::AppendAllText($file, $line, [Text.Encoding]::UTF8)
            }
            $out = @{ ok = $true } | ConvertTo-Json -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($out)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/netstatus' -and $ctx.Request.HttpMethod -eq 'GET') {
            # 网络连通性：前端据此决定"联网先 web_search，查不到再本地 RAG"还是"直接本地 RAG"。
            $json = @{ online = (Test-NetOnline) } | ConvertTo-Json -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/localip' -and $ctx.Request.HttpMethod -eq 'GET') {
            # 本机 IP 绝对地址：前端在「设置 -> 地址」后面列出，便于手机/另一台电脑访问本机服务。
            # api_port 取当前 -Api 里的端口（默认 18181），web_port 是本 WebUI 端口（18690）。
            $apiPort = 18181
            try { $apiPort = ([uri]$Api).Port } catch { }
            $addrs = @(Get-LocalIpv4)
            $json = @{
                ips     = @($addrs | ForEach-Object { $_.ip })   # 兼容旧版前端
                addrs   = @($addrs)                              # [{ip,nic}]，nic=网卡名
                api_port = $apiPort
                web_port = [int]$Port
            } | ConvertTo-Json -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/tool' -and $ctx.Request.HttpMethod -eq 'POST') {
            # Browser fetch sends JSON as UTF-8. HttpListener.Request.ContentEncoding may fall back to
            # the system ANSI code page when Content-Type does not include charset=utf-8, which turns
            # Chinese tool arguments into mojibake such as "æµ™å¤§". Always decode tool JSON as UTF-8.
            $reader = [IO.StreamReader]::new($ctx.Request.InputStream, [Text.Encoding]::UTF8, $true)
            $bodyText = $reader.ReadToEnd()
            $payload = $bodyText | ConvertFrom-Json
            $toolName = [string]$payload.name
            $toolArgs = $payload.arguments
            $result = Invoke-LMTool $toolName $toolArgs
            $json = @{ ok = $true; result = $result } | ConvertTo-Json -Depth 8 -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/chat/save' -and $ctx.Request.HttpMethod -eq 'POST') {
            $reader = [IO.StreamReader]::new($ctx.Request.InputStream, [Text.Encoding]::UTF8, $true)
            $payload = $reader.ReadToEnd() | ConvertFrom-Json
            $result = Save-ChatMessages $payload
            $json = @{ ok = $true; result = $result } | ConvertTo-Json -Depth 4 -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/chat/list' -and $ctx.Request.HttpMethod -eq 'GET') {
            $json = @{ ok = $true; result = (Get-ChatList) } | ConvertTo-Json -Depth 4 -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/api/chat/get' -and $ctx.Request.HttpMethod -eq 'GET') {
            $json = @{ ok = $true; result = (Get-ChatById ([string]$ctx.Request.QueryString['id'])) } | ConvertTo-Json -Depth 6 -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/agent' -or $path -eq '/agent/') {
            # Windows 原生应用的 myAgent 风格界面（深色主题 + 侧栏 + 滑出面板）。
            $agentPage = Join-Path $root 'windows\ui\index.html'
            if (Test-Path $agentPage) {
                $bytes = [IO.File]::ReadAllBytes($agentPage)
                $res.ContentType = 'text/html; charset=utf-8'
            } else {
                $res.StatusCode = 404
                $bytes = [Text.Encoding]::UTF8.GetBytes('windows\ui\index.html not found')
            }
        } elseif ($path -eq '/agent.js') {
            # 复用根目录 index.html 的核心 JS（工具循环 / SSE / 记忆注入 / 上下文裁剪），
            # 只取 <script> ... </script> 里的正文，避免两份实现漂移。
            try {
                $core = [IO.File]::ReadAllText((Join-Path $root 'index.html'), [Text.Encoding]::UTF8)
                $m = [regex]::Match($core, '(?s)<script>\s*([\s\S]*?)\s*</script>')
                $js = if ($m.Success) { $m.Groups[1].Value } else { '' }
                $bytes = [Text.Encoding]::UTF8.GetBytes($js)
                $res.ContentType = 'application/javascript; charset=utf-8'
            } catch {
                $res.StatusCode = 500
                $bytes = [Text.Encoding]::UTF8.GetBytes('agent.js extraction failed: ' + $_.Exception.Message)
            }
        } elseif ($path -eq '/' -or $path -eq '/index.html') {
            $bytes = [IO.File]::ReadAllBytes((Join-Path $root 'index.html'))
            $res.ContentType = 'text/html; charset=utf-8'
        } else {
            $res.StatusCode = 404
            $bytes = [Text.Encoding]::UTF8.GetBytes('Not found')
        }
        $res.Headers.Add('Cache-Control', 'no-store')
        $res.ContentLength64 = $bytes.Length
        $res.OutputStream.Write($bytes, 0, $bytes.Length)
    } catch {
        try {
            $res.StatusCode = 500
            $res.ContentType = 'application/json; charset=utf-8'
            $json = @{ ok = $false; error = [string]$_.Exception.Message } | ConvertTo-Json -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentLength64 = $bytes.Length
            $res.OutputStream.Write($bytes, 0, $bytes.Length)
        } catch {}
    } finally {
        $res.Close()
    }
}
