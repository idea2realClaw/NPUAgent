param([switch]$Classic)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$exe = Join-Path $root 'windows\src\bin\Release\net6.0-windows\NPUAgent.exe'

Write-Host "=== NPUAgent Windows (myAgent-style WebUI) ==="
if (-not (Test-Path $exe)) {
    Write-Host "==> building app..."
    DOTNET_CLI_TELEMETRY_OPTOUT=1 dotnet build (Join-Path $root 'windows\src\NPUAgentWin.csproj') -c Release -v q --nologo
}
if (-not (Test-Path $exe)) { throw "Build failed: $exe not found" }

$llama = Join-Path $root 'windows\build\llama-opencl\bin\llama-server.exe'
if (-not (Test-Path $llama)) {
    Write-Warning "llama-server.exe missing. Run windows\configure_llama_opencl.ps1 then windows\build_llama_opencl.ps1 first."
}
Write-Host "==> launching $exe $(if ($Classic) { '--classic' } else { '(myAgent UI)' })"
if ($Classic) { Start-Process -FilePath $exe -ArgumentList '--classic' } else { Start-Process -FilePath $exe }
