param(
    [int]$Port = 18690,
    [string]$Model = '',
    [string]$Api = 'http://127.0.0.1:18181',
    [int]$Nctx = 16384,
    [string]$VitCompute = ''
)
# Minimal local WebUI server for index.html.
# GET  /             -> index.html
# GET  /config.json  -> { model, api, nctx }
# GET  /memory/soul  -> Memory\Soul.md
# POST /api/tool     -> execute local tools requested by the LLM
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot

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

function Invoke-LMTool([string]$Name, $ArgsObj) {
    if ($null -eq $ArgsObj) { $ArgsObj = [pscustomobject]@{} }
    switch ($Name) {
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
            $q = [Uri]::EscapeDataString($query)
            $rss = Invoke-WebRequest -Uri "https://www.bing.com/search?format=rss&q=$q" -UseBasicParsing -TimeoutSec 20
            [xml]$xml = $rss.Content
            $items = @($xml.rss.channel.item | Select-Object -First $count)
            if ($items.Count -eq 0) { throw "web_search: no results for '$query'" }
            $lines = for ($i=0; $i -lt $items.Count; $i++) {
                $it = $items[$i]
                "$($i+1). **$($it.title)**`n   $($it.link)`n   $([string]$it.description)"
            }
            return "Search results for `"$query`" (Bing RSS):`n`n" + ($lines -join "`n`n")
        }
        default { throw "Unknown tool: '$Name'. Available tools: read, write, edit, exec, webfetch, web_search, glob, grep, get_current_time, calculator" }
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
Write-Host "WebUI: http://127.0.0.1:$Port/   (model: $Model, api: $Api)"
Write-Host "Close this window to stop the WebUI."

while ($listener.IsListening) {
    $ctx = $listener.GetContext()
    $res = $ctx.Response
    try {
        $path = $ctx.Request.Url.AbsolutePath
        if ($path -eq '/config.json') {
            $bytes = [Text.Encoding]::UTF8.GetBytes($config)
            $res.ContentType = 'application/json; charset=utf-8'
        } elseif ($path -eq '/memory/soul') {
            # Long-term memory: re-read on every request so edits to Memory\Soul.md apply without a restart.
            $soul = Join-Path (Join-Path $root 'Memory') 'Soul.md'
            $bytes = if (Test-Path $soul) { [IO.File]::ReadAllBytes($soul) } else { [byte[]]@() }
            $res.ContentType = 'text/plain; charset=utf-8'
        } elseif ($path -eq '/api/tool' -and $ctx.Request.HttpMethod -eq 'POST') {
            $reader = [IO.StreamReader]::new($ctx.Request.InputStream, $ctx.Request.ContentEncoding)
            $bodyText = $reader.ReadToEnd()
            $payload = $bodyText | ConvertFrom-Json
            $toolName = [string]$payload.name
            $toolArgs = $payload.arguments
            $result = Invoke-LMTool $toolName $toolArgs
            $json = @{ ok = $true; result = $result } | ConvertTo-Json -Depth 8 -Compress
            $bytes = [Text.Encoding]::UTF8.GetBytes($json)
            $res.ContentType = 'application/json; charset=utf-8'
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
