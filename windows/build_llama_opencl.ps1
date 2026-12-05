$ErrorActionPreference = 'Stop'
$root = 'D:\DiskD\GitHub\LocalLLMTest'
$ninjaDir = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja'
$build = Join-Path $root 'windows\build\llama-opencl'
& 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\Tools\Launch-VsDevShell.ps1' -Arch arm64 -HostArch amd64 -SkipAutomaticLocation
$env:PATH = "$ninjaDir;$env:PATH"
$cmake = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe'
& $cmake --build $build --target llama-server --parallel 8 2>&1 | Select-Object -Last 50
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "BUILD_OK"
Get-ChildItem -Path $build -Filter 'llama-server.exe' -Recurse | ForEach-Object { Write-Host ("EXE=" + $_.FullName + " bytes=" + $_.Length) }
Get-ChildItem -Path $build -Filter 'ggml-opencl.dll' -Recurse | ForEach-Object { Write-Host ("DLL=" + $_.FullName + " bytes=" + $_.Length) }
Get-ChildItem -Path $build -Filter 'adreno-opencl-kernels.dll' -Recurse | ForEach-Object { Write-Host ("KERNEL_DLL=" + $_.FullName + " bytes=" + $_.Length) }
