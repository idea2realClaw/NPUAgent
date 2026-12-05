$ErrorActionPreference = 'Stop'
$root = 'D:\DiskD\GitHub\LocalLLMTest'
$cmake = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe'
$ninjaDir = 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja'
$build = Join-Path $root 'windows\build\llama-opencl'

# ARM64 host toolchain (host x64 -> target arm64), same as the Vulkan build.
& 'C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\Tools\Launch-VsDevShell.ps1' -Arch arm64 -HostArch amd64 -SkipAutomaticLocation
$env:PATH = "$ninjaDir;$env:PATH"

# OpenCL headers (Khronos) + ARM64 import lib generated from Qualcomm's ICD loader.
$clInclude = Join-Path $root 'windows\build\opencl-headers\OpenCL-Headers-main'
$clLib     = Join-Path $root 'windows\build\opencl-arm64\OpenCL.lib'
$pythonExe = 'D:\.venv\Scripts\python.exe'

Write-Host "=== OpenCL env check ==="
Write-Host "cl.h:  $(Test-Path (Join-Path $clInclude 'CL\cl.h'))"
Write-Host "lib:   $(Test-Path $clLib)"
Write-Host "python:$(Test-Path $pythonExe)"
Write-Host "ninja: $(Test-Path (Join-Path $ninjaDir 'ninja.exe'))"

# 复用现有 build 目录（若存在）。-D 参数会覆盖 CMakeCache 里的旧值，无需删除重建
# （删除整个目录会触发沙箱的批量删除保护）。
if (-not (Test-Path $build)) { New-Item -ItemType Directory -Force -Path $build | Out-Null }
& $cmake -S (Join-Path $root 'third_party\llama.cpp') -B $build -G Ninja `
  -DCMAKE_BUILD_TYPE=Release `
  -DLLAMA_BUILD_SERVER=ON -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF `
  -DGGML_OPENCL=ON -DGGML_VULKAN=OFF -DGGML_NATIVE=ON -DGGML_OPENMP=OFF `
  -DGGML_OPENCL_USE_ADRENO_KERNELS=ON -DGGML_OPENCL_USE_ADRENO_BIN_KERNELS=ON `
  "-DOpenCL_INCLUDE_DIR=$clInclude" "-DOpenCL_LIBRARY=$clLib" `
  "-DPython3_EXECUTABLE=$pythonExe" 2>&1 | Select-Object -Last 80
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "CONFIGURE_OK"
