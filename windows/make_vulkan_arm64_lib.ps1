$ErrorActionPreference = 'Stop'
# Generate an ARM64 import library for the system Vulkan loader (vulkan-1.dll),
# because the installed Vulkan SDK only ships an x64 vulkan-1.lib.
$dumpbin = 'C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Tools\MSVC\14.44.35207\bin\Hostx64\arm64\dumpbin.exe'
$dlltool = 'C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Tools\Llvm\ARM64\bin\llvm-dlltool.exe'
$systemDll = 'C:\Windows\System32\vulkan-1.dll'
$outDir = 'D:\DiskD\GitHub\LocalLLMTest\windows\build\vulkan-arm64'
$def = Join-Path $outDir 'vulkan-1.def'
$lib = Join-Path $outDir 'vulkan-1.lib'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

Write-Host "=== dumping exports from $systemDll ==="
$raw = & $dumpbin /EXPORTS $systemDll 2>&1 | Out-String
# Parse the export table rows: " ordinal hint RVA name"
$names = @()
foreach ($line in ($raw -split "`r?`n")) {
  if ($line -match '^\s*\d+\s+[0-9A-Fa-f]+\s+[0-9A-Fa-f]+\s+(\S+)\s*$') {
    $n = $matches[1]
    if ($n -like 'vk*') { $names += $n }
  }
}
$names = $names | Sort-Object -Unique
Write-Host "exports found: $($names.Count)"
if ($names.Count -lt 10) { throw "Too few exports parsed; aborting." }
Write-Host "sample: $($names[0..4] -join ', ')"

"LIBRARY vulkan-1`nEXPORTS" | Set-Content -Path $def -Encoding ASCII
$names | ForEach-Object { "    $_" } | Add-Content -Path $def -Encoding ASCII

Write-Host "=== generating ARM64 import lib ==="
& $dlltool -m arm64 -d $def -l $lib -D vulkan-1.dll 2>&1 | Select-Object -Last 20
if ($LASTEXITCODE -ne 0) { throw "llvm-dlltool failed with exit $LASTEXITCODE" }
Get-Item $lib | ForEach-Object { Write-Host ("LIB_OK=" + $_.FullName + " bytes=" + $_.Length) }
