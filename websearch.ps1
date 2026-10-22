# Multi-engine web search for serve.ps1 (dot-sourced).
#
# Ported from Zagent backend\web_search (IndependentSearchProvider + Aggregator):
#   * every enabled engine is queried CONCURRENTLY (System.Net.Http.HttpClient tasks);
#   * two-tier wait policy: nothing is cancelled before MIN_WAIT; inside the soft window
#     3 contributing engines are required to stop early, after it 2; HARD is the ceiling;
#   * hits are de-duplicated by canonical URL and ranked with Reciprocal Rank Fusion (k=60),
#     keeping the longest snippet; ties break on engine priority order;
#   * Bing decoy-page detection, anti-bot block markers, redirect unwrapping
#     (DuckDuckGo uddg, Bing /ck/a u=a1<b64>, Baidu /link HEAD resolution).
#
# Engines (priority order, same as Zagent's search_config.toml priority_hint):
#   firecrawl(100) exa(99) bing(98) baidu(97) duckduckgo(96)  - keyless
#   brave(90) tavily(85)                                       - need an API key
# API keys: env BRAVE_API_KEY / TAVILY_API_KEY, or data\search_keys.json {"brave":"..","tavily":".."}
# (data\ is git-ignored). Engines without a key are skipped silently.
#
# Not ported: browser (headless) upgrade, per-engine health scoring and daily quota store,
# the 14 other keyed engines. Those need Playwright / a persistent DB; see the commit message.

Add-Type -AssemblyName System.Net.Http
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls13 }
catch { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 }

$script:WsSoftSeconds = 10.0
$script:WsHardSeconds = 20.0
$script:WsMinWaitSeconds = 2.5
$script:WsRrfK = 60
$script:WsUserAgent = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36'

function New-WsHttpClient([bool]$FollowRedirects) {
    $h = New-Object System.Net.Http.HttpClientHandler
    $h.AutomaticDecompression = [Net.DecompressionMethods]::GZip -bor [Net.DecompressionMethods]::Deflate
    $h.AllowAutoRedirect = $FollowRedirects
    $c = New-Object System.Net.Http.HttpClient($h)
    $c.Timeout = [TimeSpan]::FromSeconds(30)
    return $c
}
$script:WsHttp = New-WsHttpClient $true
$script:WsHttpNoRedirect = New-WsHttpClient $false

# ---------- small helpers ----------
function ConvertFrom-WsHtml([string]$S) {
    if ([string]::IsNullOrEmpty($S)) { return '' }
    $t = [regex]::Replace($S, '<[^>]+>', '')
    $t = [Net.WebUtility]::HtmlDecode($t)
    return ([regex]::Replace($t, '\s+', ' ')).Trim()
}

function Test-WsHttpUrl([string]$U) { return ($U -match '^https?://[^/\s]+') }

function Get-WsQueryParam([string]$Url, [string]$Name) {
    $m = [regex]::Match($Url, '[?&]' + [regex]::Escape($Name) + '=([^&#]*)')
    if (-not $m.Success) { return $null }
    try { return [Uri]::UnescapeDataString($m.Groups[1].Value) } catch { return $m.Groups[1].Value }
}

function ConvertFrom-WsBase64Url([string]$V) {
    try {
        $s = $V.Replace('-', '+').Replace('_', '/')
        $s = $s + ('=' * ((4 - ($s.Length % 4)) % 4))
        return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($s))
    } catch { return $null }
}

# Recover the target of a known redirect wrapper (DuckDuckGo ?uddg=, Bing &u=a1<b64>); otherwise unchanged.
function Resolve-WsRedirect([string]$Href) {
    $h = $Href
    if ($h.StartsWith('//')) { $h = 'https:' + $h }
    $uddg = Get-WsQueryParam $h 'uddg'
    if ($uddg -and (Test-WsHttpUrl $uddg)) { return $uddg }
    $u = Get-WsQueryParam $h 'u'
    if ($u -and $u.StartsWith('a1')) {
        $d = ConvertFrom-WsBase64Url $u.Substring(2)
        if ($d -and (Test-WsHttpUrl $d)) { return $d }
    }
    return $h
}

# Canonical dedup key: lower-case host without www., no trailing slash, sorted query, no fragment.
function Get-WsDedupKey([string]$Url) {
    try {
        $uri = [Uri]$Url
        $host_ = $uri.Host.ToLowerInvariant()
        if ($host_.StartsWith('www.')) { $host_ = $host_.Substring(4) }
        $path = $uri.AbsolutePath.TrimEnd('/')
        $q = $uri.Query.TrimStart('?')
        if ($q) { $q = (($q -split '&' | Sort-Object) -join '&') }
        $key = "$host_$path"
        if ($q) { $key = "$key`?$q" }
        return $key
    } catch { return $Url.ToLowerInvariant() }
}

function New-WsHit([string]$Title, [string]$Url, [string]$Snippet, [int]$Rank) {
    return [pscustomobject]@{ title = $Title; url = $Url; snippet = $Snippet; rank = $Rank }
}

function Get-WsKey([string]$Id) {
    $envName = ($Id.ToUpperInvariant() + '_API_KEY')
    $v = [Environment]::GetEnvironmentVariable($envName)
    if ($v) { return $v.Trim() }
    $file = Join-Path (Join-Path $PSScriptRoot 'data') 'search_keys.json'
    if (Test-Path -LiteralPath $file) {
        try {
            $j = [IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) | ConvertFrom-Json
            $p = $j.PSObject.Properties[$Id]
            if ($p -and $p.Value) { return ([string]$p.Value).Trim() }
        } catch { }
    }
    return $null
}

function New-WsRequest([string]$Method, [string]$Url, [string]$Body, [string]$ContentType, [hashtable]$Headers) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::new($Method), $Url)
    [void]$req.Headers.TryAddWithoutValidation('User-Agent', $script:WsUserAgent)
    [void]$req.Headers.TryAddWithoutValidation('Accept', 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8')
    [void]$req.Headers.TryAddWithoutValidation('Accept-Language', 'en-US,en;q=0.9')
    if ($Headers) { foreach ($k in $Headers.Keys) { [void]$req.Headers.Remove($k); [void]$req.Headers.TryAddWithoutValidation($k, [string]$Headers[$k]) } }
    if ($Body) { $req.Content = New-Object System.Net.Http.StringContent($Body, [Text.Encoding]::UTF8, $ContentType) }
    return $req
}

function Assert-WsOk([int]$Status, [string]$Engine) {
    if ($Status -lt 200 -or $Status -ge 300) { throw "$Engine HTTP $Status" }
}

# Query terms for the Bing decoy check: Latin words (2+ chars) whole, CJK runs as overlapping bigrams.
function Get-WsQueryTerms([string]$Query) {
    $terms = New-Object 'System.Collections.Generic.HashSet[string]'
    foreach ($m in [regex]::Matches($Query, '[A-Za-z0-9]{2,}')) { [void]$terms.Add($m.Value.ToLowerInvariant()) }
    foreach ($m in [regex]::Matches($Query, '[\u4e00-\u9fff]+')) {
        $run = $m.Value
        if ($run.Length -eq 1) { [void]$terms.Add($run) }
        else { for ($i = 0; $i -lt $run.Length - 1; $i++) { [void]$terms.Add($run.Substring($i, 2)) } }
    }
    return $terms
}

# ---------- engine: Bing (keyless HTML) ----------
# www.bing.com with NO market parameter (mkt/cc/setmkt return poisoned pages behind some proxies).
function Build-WsBing([string]$Query, [int]$N) {
    New-WsRequest 'GET' ("https://www.bing.com/search?q=" + [Uri]::EscapeDataString($Query)) $null $null @{}
}
function Parse-WsBing([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Bing'
    $low = $Body.ToLowerInvariant()
    foreach ($mk in @('verify you are human', 'unusual traffic from your computer', 'automated queries', [string]([char]0x9a8c + [char]0x8bc1 + [char]0x60a8 + [char]0x662f + [char]0x771f + [char]0x4eba))) {
        if ($low.Contains($mk)) { throw 'Bing blocked (verification page)' }
    }
    if (-not $low.Contains('b_algo')) { throw 'Bing returned no result list (soft block)' }
    $blocks = [regex]::Matches($Body, '(?s)<li[^>]+class="[^"]*\bb_algo\b[^"]*"[^>]*>.*?(?=<li[^>]+class="[^"]*\bb_algo\b|</ol>|$)')
    $rows = New-Object System.Collections.Generic.List[object]
    foreach ($b in $blocks) {
        $a = [regex]::Match($b.Value, '(?s)<h2[^>]*>\s*<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>')
        if (-not $a.Success) { continue }
        $href = [Net.WebUtility]::HtmlDecode($a.Groups[1].Value)
        $url = Resolve-WsRedirect $href
        if (-not (Test-WsHttpUrl $url)) { continue }
        $sn = [regex]::Match($b.Value, '(?s)<p[^>]*class="[^"]*b_lineclamp[^"]*"[^>]*>(.*?)</p>')
        if (-not $sn.Success) { $sn = [regex]::Match($b.Value, '(?s)class="b_caption[^"]*".*?<p[^>]*>(.*?)</p>') }
        if (-not $sn.Success) { $sn = [regex]::Match($b.Value, '(?s)<p[^>]*>(.*?)</p>') }
        $rows.Add([pscustomobject]@{ title = (ConvertFrom-WsHtml $a.Groups[2].Value); url = $url; href = $href; snippet = $(if ($sn.Success) { ConvertFrom-WsHtml $sn.Groups[1].Value } else { '' }) })
        if ($rows.Count -ge 10 -and $rows.Count -ge $N) { break }
    }
    # Decoy page: HTTP 200 + a full result list, but for an unrelated query. Genuine SERPs overlap the
    # query 0.8-1.0, decoys 0.0 (measured in Zagent); threshold 0.2.
    $terms = Get-WsQueryTerms $Query
    if ($terms.Count -gt 0 -and $rows.Count -gt 0) {
        $sample = @($rows | Select-Object -First 10)
        $matched = 0
        foreach ($r in $sample) {
            $hay = ($r.title + ' ' + $r.href).ToLowerInvariant()
            foreach ($t in $terms) { if ($hay.Contains($t)) { $matched++; break } }
        }
        if (($matched / $sample.Count) -lt 0.2) { throw 'Bing decoy page (results unrelated to the query)' }
    }
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($r in $rows) {
        if ($hits.Count -ge $N) { break }
        $hits.Add((New-WsHit $r.title $r.url $r.snippet $hits.Count))
    }
    return ,$hits.ToArray()
}

# ---------- engine: DuckDuckGo (keyless HTML, POST) ----------
function Build-WsDuckDuckGo([string]$Query, [int]$N) {
    $form = 'q=' + [Uri]::EscapeDataString($Query) + '&kl=us-en&b='
    New-WsRequest 'POST' 'https://html.duckduckgo.com/html/' $form 'application/x-www-form-urlencoded' @{}
}
function Parse-WsDuckDuckGo([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'DuckDuckGo'
    $low = $Body.ToLowerInvariant()
    if ($low.Contains('anomaly-modal') -or $low.Contains('anomaly.js')) { throw 'DuckDuckGo blocked (anomaly page)' }
    $anchors = [regex]::Matches($Body, '(?s)<a\b[^>]*class="[^"]*\bresult__a\b[^"]*"[^>]*>(.*?)</a>')
    $hits = New-Object System.Collections.Generic.List[object]
    $seen = New-Object 'System.Collections.Generic.HashSet[string]'
    for ($i = 0; $i -lt $anchors.Count -and $hits.Count -lt $N; $i++) {
        $a = $anchors[$i]
        $hm = [regex]::Match($a.Value, 'href="([^"]+)"')
        if (-not $hm.Success) { continue }
        $url = Resolve-WsRedirect ([Net.WebUtility]::HtmlDecode($hm.Groups[1].Value))
        if (-not (Test-WsHttpUrl $url) -or -not $seen.Add($url)) { continue }
        $end = if ($i + 1 -lt $anchors.Count) { $anchors[$i + 1].Index } else { $Body.Length }
        $block = $Body.Substring($a.Index, $end - $a.Index)
        $sn = [regex]::Match($block, '(?s)class="[^"]*\bresult__snippet\b[^"]*"[^>]*>(.*?)</(?:a|div|td)>')
        $hits.Add((New-WsHit (ConvertFrom-WsHtml $a.Groups[1].Value) $url $(if ($sn.Success) { ConvertFrom-WsHtml $sn.Groups[1].Value } else { '' }) $hits.Count))
    }
    return ,$hits.ToArray()
}

# ---------- engine: Baidu (keyless HTML) ----------
function Build-WsBaidu([string]$Query, [int]$N) {
    New-WsRequest 'GET' ("https://www.baidu.com/s?wd=" + [Uri]::EscapeDataString($Query) + "&rn=$N") $null $null @{ 'Accept-Language' = 'zh-CN,zh;q=0.9,en;q=0.8' }
}
# Baidu wraps every result in /link?url=<opaque>; a HEAD answers 302 Location: <target>. Resolved
# concurrently, best-effort (a failed lookup keeps the wrapper instead of dropping the hit).
function Resolve-WsBaiduWrappers($Hits) {
    $idx = New-Object System.Collections.Generic.List[int]
    $tasks = New-Object System.Collections.Generic.List[object]
    $cts = New-Object System.Threading.CancellationTokenSource
    $cts.CancelAfter(5000)
    for ($i = 0; $i -lt $Hits.Count; $i++) {
        $u = $Hits[$i].url
        if ($u -match '^https?://([^/]+\.)?baidu\.com/link\?') {
            $req = New-WsRequest 'HEAD' $u $null $null @{}
            $idx.Add($i); $tasks.Add($script:WsHttpNoRedirect.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead, $cts.Token))
        }
    }
    for ($k = 0; $k -lt $tasks.Count; $k++) {
        try {
            $t = $tasks[$k]
            if ($t.Wait(5000)) {
                $loc = $t.Result.Headers.Location
                if ($loc -and (Test-WsHttpUrl $loc.AbsoluteUri)) { $Hits[$idx[$k]].url = $loc.AbsoluteUri }
            }
        } catch { }
    }
    $cts.Cancel()
}
function Parse-WsBaidu([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Baidu'
    foreach ($mk in @([string]([char]0x767e + [char]0x5ea6 + [char]0x5b89 + [char]0x5168 + [char]0x9a8c + [char]0x8bc1), [string]([char]0x9a8c + [char]0x8bc1 + [char]0x7801), 'security verification')) {
        if ($Body.Contains($mk)) { throw 'Baidu blocked (security verification)' }
    }
    $blocks = [regex]::Matches($Body, '(?s)<div[^>]+class="[^"]*\bc-container\b[^"]*"[^>]*>.*?(?=<div[^>]+class="[^"]*\bc-container\b|</body>|$)')
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($b in $blocks) {
        if ($hits.Count -ge $N) { break }
        $a = [regex]::Match($b.Value, '(?s)<h3[^>]*>.*?<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>')
        if (-not $a.Success) { continue }
        $url = [Net.WebUtility]::HtmlDecode($a.Groups[1].Value)
        if (-not (Test-WsHttpUrl $url)) { continue }
        $sn = [regex]::Match($b.Value, '(?s)class="[^"]*\bc-abstract\b[^"]*"[^>]*>(.*?)</(?:div|span|p)>')
        if (-not $sn.Success) { $sn = [regex]::Match($b.Value, '(?s)class="[^"]*content[^"]*"[^>]*>(.*?)</(?:div|span|p)>') }
        $hits.Add((New-WsHit (ConvertFrom-WsHtml $a.Groups[2].Value) $url $(if ($sn.Success) { ConvertFrom-WsHtml $sn.Groups[1].Value } else { '' }) $hits.Count))
    }
    Resolve-WsBaiduWrappers $hits
    return ,$hits.ToArray()
}

# ---------- engine: Exa (keyless public MCP endpoint) ----------
function Build-WsExa([string]$Query, [int]$N) {
    $payload = @{ jsonrpc = '2.0'; id = ([guid]::NewGuid().ToString('N').Substring(0, 16)); method = 'tools/call'
                  params = @{ name = 'web_search_exa'; arguments = @{ query = $Query; num_results = $N } } } | ConvertTo-Json -Depth 6 -Compress
    New-WsRequest 'POST' 'https://mcp.exa.ai/mcp?tools=web_search_exa' $payload 'application/json' @{ 'Accept' = 'application/json, text/event-stream' }
}
# Plain JSON or SSE ("data: {...}" lines; the last complete payload wins).
function ConvertFrom-WsJsonRpc([string]$Text) {
    $t = $Text.Trim()
    if (-not $t) { return $null }
    try { $o = $t | ConvertFrom-Json; if ($o) { return $o } } catch { }
    $env_ = $null
    foreach ($line in ($t -split "`n")) {
        $l = $line.Trim()
        if (-not $l.StartsWith('data:')) { continue }
        $chunk = $l.Substring(5).Trim()
        if (-not $chunk -or $chunk -eq '[DONE]') { continue }
        try { $env_ = $chunk | ConvertFrom-Json } catch { }
    }
    return $env_
}
# Exa's public MCP renders hits as labelled text: "Title: ..\nURL: ..\nPublished: ..\nHighlights:\n<body>".
function ConvertFrom-WsExaText([string]$Text, [int]$N) {
    $hits = New-Object System.Collections.Generic.List[object]
    $sections = [regex]::Split(($Text -replace "`r`n?", "`n"), '\n(?=Title:)')
    foreach ($sec in $sections) {
        if ($hits.Count -ge $N) { break }
        $s = $sec.Trim()
        if (-not $s.StartsWith('Title:')) { continue }
        $title = ([regex]::Match($s, '(?m)^Title:\s*(.+)$')).Groups[1].Value.Trim()
        $url = ([regex]::Match($s, '(?m)^URL:\s*(.+)$')).Groups[1].Value.Trim()
        $body = ''
        $bm = [regex]::Match($s, '(?ms)^(?:Highlights|Text):\s*(.*)$')
        if ($bm.Success) { $body = ([regex]::Replace($bm.Groups[1].Value, '\s+', ' ')).Trim(); if ($body.Length -gt 600) { $body = $body.Substring(0, 600) } }
        if ($title -eq 'N/A') { $title = '' }     # Exa writes a literal N/A when a page has no title
        if (Test-WsHttpUrl $url) { $hits.Add((New-WsHit $(if ($title) { $title } else { $url }) $url $body $hits.Count)) }
    }
    return ,$hits.ToArray()
}
function Parse-WsExa([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Exa'
    $env_ = ConvertFrom-WsJsonRpc $Body
    if (-not $env_) { throw 'Exa MCP returned an unparsable response' }
    if ($env_.error) { throw ('Exa MCP error: ' + $env_.error.message) }
    $result = $env_.result
    if (-not $result) { throw 'Exa MCP returned no result' }
    $items = $null
    if ($result.structuredContent -and $result.structuredContent.results) { $items = @($result.structuredContent.results) }
    if (-not $items -and $result.content) {
        foreach ($c in @($result.content)) {
            if (-not $c.text) { continue }
            try { $j = $c.text | ConvertFrom-Json; if ($j.results) { $items = @($j.results); break } } catch { }
        }
    }
    if ($items) {
        $hits = New-Object System.Collections.Generic.List[object]
        foreach ($it in $items) {
            if ($hits.Count -ge $N) { break }
            if (-not (Test-WsHttpUrl ([string]$it.url))) { continue }
            $sn = [string]$it.summary
            if (-not $sn) { $sn = [string]$it.text }
            if (-not $sn -and $it.highlights) { $sn = (@($it.highlights) -join ' ') }
            if ($sn.Length -gt 600) { $sn = $sn.Substring(0, 600) }
            $hits.Add((New-WsHit $(if ($it.title) { [string]$it.title } else { [string]$it.url }) ([string]$it.url) $sn $hits.Count))
        }
        return ,$hits.ToArray()
    }
    $text = (@($result.content) | Where-Object { $_.text } | ForEach-Object { $_.text }) -join "`n`n"
    return ,(ConvertFrom-WsExaText $text $N)
}

# ---------- engine: Firecrawl (keyless mode) ----------
function Build-WsFirecrawl([string]$Query, [int]$N) {
    $payload = @{ query = $Query; limit = [Math]::Min([Math]::Max($N, 1), 100); sources = @(@{ type = 'web' }) } | ConvertTo-Json -Depth 4 -Compress
    $hdr = @{ 'Accept' = 'application/json' }
    $key = Get-WsKey 'firecrawl'
    if ($key) { $hdr['Authorization'] = "Bearer $key" }
    New-WsRequest 'POST' 'https://api.firecrawl.dev/v2/search' $payload 'application/json' $hdr
}
function Parse-WsFirecrawl([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Firecrawl'
    $j = $Body | ConvertFrom-Json
    if ($j.success -eq $false) { throw ('Firecrawl refused the search: ' + $(if ($j.error) { $j.error } elseif ($j.warning) { $j.warning } else { 'unspecified' })) }
    if (-not $j.data -or $null -eq $j.data.web) { throw "Firecrawl response has no 'data.web' list" }
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($it in @($j.data.web)) {
        if ($hits.Count -ge $N) { break }
        if (-not (Test-WsHttpUrl ([string]$it.url))) { continue }
        $sn = [string]$it.description
        if (-not $sn) { $sn = [string]$it.markdown }
        if ($sn.Length -gt 600) { $sn = $sn.Substring(0, 600) }
        $hits.Add((New-WsHit $(if ($it.title) { [string]$it.title } else { [string]$it.url }) ([string]$it.url) $sn $hits.Count))
    }
    return ,$hits.ToArray()
}

# ---------- engine: Brave (API key) ----------
function Build-WsBrave([string]$Query, [int]$N) {
    $cnt = [Math]::Min([Math]::Max($N, 1), 20)
    New-WsRequest 'GET' ("https://api.search.brave.com/res/v1/web/search?q=" + [Uri]::EscapeDataString($Query) + "&count=$cnt&extra_snippets=true") $null $null @{ 'Accept' = 'application/json'; 'X-Subscription-Token' = (Get-WsKey 'brave') }
}
function Parse-WsBrave([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Brave'
    $j = $Body | ConvertFrom-Json
    if (-not $j.web) { throw 'Brave response carried no web bucket' }
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($it in @($j.web.results)) {
        if ($hits.Count -ge $N) { break }
        if (-not (Test-WsHttpUrl ([string]$it.url))) { continue }
        $parts = New-Object System.Collections.Generic.List[string]
        if ($it.description) { $parts.Add(([string]$it.description).Trim()) }
        foreach ($x in @($it.extra_snippets)) { if ($x -and -not $parts.Contains(([string]$x).Trim())) { $parts.Add(([string]$x).Trim()) } }
        $sn = ConvertFrom-WsHtml ($parts -join ' ')
        if ($sn.Length -gt 600) { $sn = $sn.Substring(0, 600) }
        $hits.Add((New-WsHit (ConvertFrom-WsHtml ([string]$it.title)) ([string]$it.url) $sn $hits.Count))
    }
    return ,$hits.ToArray()
}

# ---------- engine: Tavily (API key) ----------
function Build-WsTavily([string]$Query, [int]$N) {
    $payload = @{ query = $Query; search_depth = 'basic'; max_results = [Math]::Min([Math]::Max($N, 1), 20); include_answer = $false; include_raw_content = $false } | ConvertTo-Json -Compress
    New-WsRequest 'POST' 'https://api.tavily.com/search' $payload 'application/json' @{ 'Authorization' = ('Bearer ' + (Get-WsKey 'tavily')); 'Accept' = 'application/json' }
}
function Parse-WsTavily([string]$Body, [int]$Status, [string]$Query, [int]$N) {
    Assert-WsOk $Status 'Tavily'
    $j = $Body | ConvertFrom-Json
    if ($null -eq $j.results) { throw 'Tavily response has no results list' }
    $hits = New-Object System.Collections.Generic.List[object]
    foreach ($it in @($j.results)) {
        if ($hits.Count -ge $N) { break }
        if (-not (Test-WsHttpUrl ([string]$it.url))) { continue }
        $sn = [string]$it.content
        if ($sn.Length -gt 600) { $sn = $sn.Substring(0, 600) }
        $hits.Add((New-WsHit $(if ($it.title) { [string]$it.title } else { [string]$it.url }) ([string]$it.url) $sn $hits.Count))
    }
    return ,$hits.ToArray()
}

# Engine roster, highest priority first (ties in fusion break in this order).
function Get-WsEngines {
    return @(
        @{ id = 'firecrawl';  name = 'Firecrawl';  needsKey = $false },
        @{ id = 'exa';        name = 'Exa';        needsKey = $false },
        @{ id = 'bing';       name = 'Bing';       needsKey = $false },
        @{ id = 'baidu';      name = ([string]([char]0x767e + [char]0x5ea6)); needsKey = $false },
        @{ id = 'duckduckgo'; name = 'DuckDuckGo'; needsKey = $false },
        @{ id = 'brave';      name = 'Brave';      needsKey = $true },
        @{ id = 'tavily';     name = 'Tavily';     needsKey = $true }
    )
}

function Invoke-WsEngineFunc([string]$Kind, [string]$Id) {
    $map = @{ firecrawl = 'Firecrawl'; exa = 'Exa'; bing = 'Bing'; baidu = 'Baidu'; duckduckgo = 'DuckDuckGo'; brave = 'Brave'; tavily = 'Tavily' }
    return "$Kind-Ws$($map[$Id])"
}

function Invoke-WebSearch([string]$Query, [int]$Count = 5, [string]$Provider = '') {
    $Count = [Math]::Min([Math]::Max($Count, 1), 10)
    $fetchN = [Math]::Max($Count, 10)       # fetch deeper lists than needed: RRF gains from agreement across engines
    $engines = @(Get-WsEngines | Where-Object { -not $_.needsKey -or (Get-WsKey $_.id) })
    $prov = $Provider.Trim().ToLowerInvariant()
    if ($prov -and ($engines | Where-Object { $_.id -eq $prov })) { $engines = @($engines | Where-Object { $_.id -eq $prov }) }

    # Start every engine concurrently.
    $runs = New-Object System.Collections.Generic.List[object]
    foreach ($e in $engines) {
        $run = [pscustomobject]@{ e = $e; task = $null; cts = $null; done = $false; hits = @(); err = $null; ms = 0 }
        try {
            $req = & (Invoke-WsEngineFunc 'Build' $e.id) $Query $fetchN
            $run.cts = New-Object System.Threading.CancellationTokenSource
            $run.cts.CancelAfter([int]($script:WsHardSeconds * 1000))
            $run.task = $script:WsHttp.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseContentRead, $run.cts.Token)
        } catch { $run.done = $true; $run.err = $_.Exception.Message }
        $runs.Add($run)
    }

    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        foreach ($r in $runs) {
            if ($r.done -or -not $r.task.IsCompleted) { continue }
            $r.done = $true; $r.ms = [int]$sw.ElapsedMilliseconds
            try {
                if ($r.task.IsCanceled) { throw 'timed out' }
                if ($r.task.IsFaulted) { throw $r.task.Exception.GetBaseException().Message }
                $resp = $r.task.Result
                $body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
                $parsed = & (Invoke-WsEngineFunc 'Parse' $r.e.id) $body ([int]$resp.StatusCode) $Query $fetchN
                $r.hits = @($parsed | ForEach-Object { $_ })
            } catch { $r.err = $_.Exception.Message }
        }
        $pending = @($runs | Where-Object { -not $_.done }).Count
        if ($pending -eq 0) { break }
        $el = $sw.Elapsed.TotalSeconds
        if ($el -ge $script:WsHardSeconds) { break }
        if ($el -ge $script:WsMinWaitSeconds) {
            $need = if ($el -lt $script:WsSoftSeconds) { 3 } else { 2 }
            $contrib = @($runs | Where-Object { $_.done -and $_.hits.Count -gt 0 }).Count
            if ($contrib -ge $need) { break }
        }
        Start-Sleep -Milliseconds 50
    }
    foreach ($r in $runs) { if (-not $r.done -and $r.cts) { try { $r.cts.Cancel() } catch { } } }

    # Fuse: dedup by canonical URL, Reciprocal Rank Fusion, keep the longest snippet.
    $merged = @{}
    $order = 0
    $sources = New-Object System.Collections.Generic.List[string]
    foreach ($r in $runs) {
        if ($r.hits.Count -eq 0) { continue }
        $sources.Add($r.e.name)
        foreach ($h in $r.hits) {
            $key = Get-WsDedupKey $h.url
            $contribution = 1.0 / ($script:WsRrfK + $h.rank)
            if ($merged.ContainsKey($key)) {
                $m = $merged[$key]
                $m.score += $contribution
                if ($h.snippet.Length -gt $m.hit.snippet.Length) { $m.hit = $h }
            } else {
                $merged[$key] = [pscustomobject]@{ hit = $h; score = $contribution; order = $order }
                $order++
            }
        }
    }
    $status = ($runs | ForEach-Object { if ($_.err) { "$($_.e.id)=FAIL($($_.err))" } elseif ($_.done) { "$($_.e.id)=$($_.hits.Count)" } else { "$($_.e.id)=pending" } }) -join ' '
    Write-Host ("[web_search] '{0}' {1:N1}s  {2}" -f $Query, $sw.Elapsed.TotalSeconds, $status)

    $ranked = @($merged.Values | Sort-Object -Property @{ Expression = 'score'; Descending = $true }, @{ Expression = 'order'; Descending = $false } | Select-Object -First $Count)

    if ($ranked.Count -eq 0) {
        # Last resort: Bing's RSS feed (what this tool used before the multi-engine port).
        try {
            $rss = Invoke-WebRequest -Uri ("https://www.bing.com/search?q=" + [Uri]::EscapeDataString($Query) + "&format=rss") -UseBasicParsing -TimeoutSec 15
            [xml]$xml = $rss.Content
            $items = @($xml.rss.channel.item | Select-Object -First $Count)
            $i = 0
            $rssHits = foreach ($it in $items) { New-WsHit ([string]$it.title) ([string]$it.link) (ConvertFrom-WsHtml ([string]$it.description)) ($i++) }
            # Same relevance gate as the Bing decoy check: the RSS feed is also served unrelated pages
            # (seen: cemetery listings for a "llama.cpp" query). Keep only rows that mention a query term.
            $terms = Get-WsQueryTerms $Query
            if ($terms.Count -gt 0) {
                $rssHits = @($rssHits | Where-Object {
                    $hay = ($_.title + ' ' + $_.url + ' ' + $_.snippet).ToLowerInvariant()
                    $ok = $false; foreach ($t in $terms) { if ($hay.Contains($t)) { $ok = $true; break } }
                    $ok
                })
            }
            if ($rssHits) {
                $ranked = @($rssHits | ForEach-Object { [pscustomobject]@{ hit = $_; score = 0; order = 0 } })
                $sources.Add('Bing RSS')
            }
        } catch { }
    }
    if ($ranked.Count -eq 0) { throw "web_search: all engines returned no results for '$Query' ($status)" }

    $lines = for ($i = 0; $i -lt $ranked.Count; $i++) {
        $h = $ranked[$i].hit
        $sn = if ($h.snippet) { if ($h.snippet.Length -gt 300) { $h.snippet.Substring(0, 300) + '...' } else { $h.snippet } } else { '(no snippet)' }
        "$($i + 1). **$($h.title)**`n   $($h.url)`n   $sn"
    }
    return "Search results for `"$Query`" ($($sources -join ', ')):`n`n" + ($lines -join "`n`n")
}
