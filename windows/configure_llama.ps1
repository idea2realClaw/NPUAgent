$ErrorActionPreference = 'Stop'
$root = 'D:\DiskD\GitHub\LocalLLMTest'
$cmake = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe'
$ninjaDir = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja'
$build = Join-Path $root 'windows\build\llama-vulkan'

# Load MSVC arm64 (host x64 -> target arm64) toolchain environment.
& 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\Tools\Launch-VsDevShell.ps1' -Arch arm64 -HostArch amd64 -SkipAutomaticLocation
$env:VULKAN_SDK = 'D:\VulkanSDK\1.4.309.0'
$env:PATH = "$ninjaDir;$env:VULKAN_SDK\Bin;$env:PATH"

Write-Host "=== env check ==="
Write-Host "INCLUDE set: $([bool]$env:INCLUDE)"
Write-Host "LIB set: $([bool]$env:LIB)"
Write-Host "ninja: $(Test-Path (Join-Path $ninjaDir 'ninja.exe'))"

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
& $cmake -S (Join-Path $root 'third_party\llama.cpp') -B $build -G Ninja `
  -DCMAKE_BUILD_TYPE=Release `
  -DLLAMA_BUILD_SERVER=ON -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF `
  -DGGML_VULKAN=ON -DGGML_NATIVE=ON -DGGML_OPENMP=OFF `
  "-DVulkan_LIBRARY=D:\DiskD\GitHub\LocalLLMTest\windows\build\vulkan-arm64\vulkan-1.lib" 2>&1 | Select-Object -Last 60
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "CONFIGURE_OK"
