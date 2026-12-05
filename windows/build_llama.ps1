$ErrorActionPreference = 'Stop'
$root = 'D:\DiskD\GitHub\LocalLLMTest'
$ninjaDir = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja'
$build = Join-Path $root 'windows\build\llama-vulkan'
& 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\Tools\Launch-VsDevShell.ps1' -Arch arm64 -HostArch amd64 -SkipAutomaticLocation
$env:VULKAN_SDK = 'D:\VulkanSDK\1.4.309.0'
$env:PATH = "$ninjaDir;$env:VULKAN_SDK\Bin;$env:PATH"
$cmake = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe'
& $cmake --build $build --target llama-server --parallel 8 2>&1 | Select-Object -Last 40
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "BUILD_OK"
Get-ChildItem -Path $build -Filter 'llama-server.exe' -Recurse | ForEach-Object { Write-Host ("EXE=" + $_.FullName + " bytes=" + $_.Length) }
