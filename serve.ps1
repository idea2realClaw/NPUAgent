param(
    [int]$Port = 18690,
    [string]$Model = '',
    [string]$Api = 'http://127.0.0.1:18181',
    [int]$Nctx = 4096
)
# Minimal static server for index.html (no Python / Node needed).
# GET /            -> index.html
# GET /config.json -> { model, api, nctx }  (read by the page to pin the model)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://127.0.0.1:$Port/")
try { $listener.Start() } catch {
    Write-Host "Cannot listen on 127.0.0.1:$Port - $($_.Exception.Message)" -ForegroundColor Red
    Start-Sleep -Seconds 10
    exit 1
}
$config = @{ model = $Model; api = $Api; nctx = $Nctx } | ConvertTo-Json -Compress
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
        try { $res.StatusCode = 500 } catch {}
    } finally {
        $res.Close()
    }
}
