# Streaming pass-through filter for `geniex serve` output (pipeline -> console + log file).
# Prints a clear [RELOAD] line whenever the server reloads the model, and says WHICH parameter changed.
#
# Why: GenieX keeps ONE loaded model keyed by (model, nctx, ngl, device, vit_device, power_mode, ...).
# Any difference between two consecutive requests destroys the model and loads it again (25-45 s here),
# and the server itself never says why.
#
# This script is itself a pipeline function (begin/process/end below). `geniex serve` never exits, so
# anything that waits for end-of-input (e.g. `foreach ($x in $input)` at script level) would show NOTHING.
[CmdletBinding()]
param(
    [Parameter(ValueFromPipeline = $true)] $Item,
    [string]$LogFile = (Join-Path $PSScriptRoot 'logs\geniex.log'),
    [string]$ReplayFrom = ''      # test only: read lines from this file instead of the pipeline
)
begin {
    $ErrorActionPreference = 'Continue'
    $ansi = [regex]"$([char]27)\[[0-9;]*m"

    $script:prev    = $null       # params of the previous request
    $script:pending = $null       # message waiting for the real reload to start
    $script:buf     = ''          # a KeepAliveGet record can be hard-wrapped over several console lines

    function Parse-Param([string]$s) {
        $m = [regex]::Match($s, 'name=(\S+)\s+param="\{NCtx:(\d+)\s+NGpuLayers:(-?\d+)\s+DeviceID:(\S*)\s+VitDeviceID:(\S*)\s+PowerMode:(\d+)')
        if (-not $m.Success) { return $null }
        [ordered]@{ model = $m.Groups[1].Value; nctx = $m.Groups[2].Value; ngl = $m.Groups[3].Value
                    device = $m.Groups[4].Value; vit = $m.Groups[5].Value; power = $m.Groups[6].Value }
    }

    function Next-Line([string]$line) {
        if ($line -match 'KeepAliveGet') { $script:buf = $line }
        elseif ($script:buf -ne '' -and $script:buf -notmatch 'PowerMode:\d+') { $script:buf += ' ' + $line.Trim() }

        if ($script:buf -ne '' -and $script:buf -match 'PowerMode:\d+') {
            $cur = Parse-Param ($script:buf -replace '\s+', ' ')
            $script:buf = ''
            if ($cur) {
                $ts = Get-Date -Format 'HH:mm:ss'
                if ($null -eq $script:prev) {
                    $script:pending = "[RELOAD] $ts first load: $($cur.model)  nctx=$($cur.nctx) device=$($cur.device) vit='$($cur.vit)'"
                } else {
                    $diff = @(foreach ($k in $cur.Keys) { if ($script:prev[$k] -ne $cur[$k]) { "$k '$($script:prev[$k])' -> '$($cur[$k])'" } })
                    if ($diff.Count -gt 0) {
                        $script:pending = "[RELOAD] $ts model reloaded, request params changed: " + ($diff -join '; ')
                    } else {
                        $script:pending = $null
                        return "[REUSE]  $ts same params, cached model reused (no reload)"
                    }
                }
                $script:prev = $cur
            }
        }
        # the real (re)load starts when llama.cpp reports tensors being offloaded
        if ($script:pending -and $line -match 'load_tensors: offloaded') {
            $m = $script:pending; $script:pending = $null; return $m
        }
        return $null
    }

    if ($ReplayFrom) {
        foreach ($r in [IO.File]::ReadLines($ReplayFrom, [Text.Encoding]::Unicode)) {
            $o = Next-Line ($ansi.Replace($r, ''))
            if ($o) { Write-Output $o }
        }
        return
    }
    New-Item -ItemType Directory -Force (Split-Path $LogFile) | Out-Null
    $script:writer = New-Object IO.StreamWriter($LogFile, $false, (New-Object Text.UTF8Encoding $false))
    $script:writer.AutoFlush = $true
}
process {
    if ($ReplayFrom) { return }
    $raw = if ($Item -is [string]) { $Item } else { "$Item" }   # ErrorRecord (stderr via 2>&1) -> its text
    [Console]::Out.WriteLine($raw); [Console]::Out.Flush()
    $line = $ansi.Replace($raw, '')
    $script:writer.WriteLine($line)
    $o = Next-Line $line
    if ($o) {
        if ($o.StartsWith('[RELOAD]')) { Write-Host $o -ForegroundColor Yellow } else { Write-Host $o -ForegroundColor DarkGray }
        $script:writer.WriteLine($o)
    }
}
end { if ($script:writer) { $script:writer.Dispose() } }
