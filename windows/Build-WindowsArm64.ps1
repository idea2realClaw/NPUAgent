[CmdletBinding()]
param(
    [string]$SignedLlamaCppDirectory = '',
    [string]$BuildDirectory = '',
    [string]$DistributionDirectory = '',
    [string]$RagRuntimeDirectory = '',
    [string]$AnimationPackagesDirectory = '',
    [string]$VsDevCmd = '',
    [string]$WebView2SdkDirectory = ''
)
$ErrorActionPreference = 'Stop'
$windowsDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $windowsDir '..')).Path
if (-not $SignedLlamaCppDirectory) { $SignedLlamaCppDirectory = Join-Path $windowsDir 'Signed_llama_cpp' }
if (-not $BuildDirectory) { $BuildDirectory = Join-Path $repoRoot 'build\windows-arm64-host-signed' }
if (-not $DistributionDirectory) { $DistributionDirectory = Join-Path $repoRoot 'dist\LocalLLMTest-Windows' }
if (-not $RagRuntimeDirectory) { $RagRuntimeDirectory = Join-Path $windowsDir 'RagRuntime' }
if (-not $AnimationPackagesDirectory) { $AnimationPackagesDirectory = Join-Path $windowsDir 'PythonAnimationPackages' }
if (-not $WebView2SdkDirectory) {
    if ($env:WEBVIEW2_SDK_DIR) { $WebView2SdkDirectory = $env:WEBVIEW2_SDK_DIR }
    else { $WebView2SdkDirectory = 'C:\Temp\LocalLLMTest\WebView2Sdk\expanded\build\native' }
}
$SignedLlamaCppDirectory = [IO.Path]::GetFullPath($SignedLlamaCppDirectory)
$BuildDirectory = [IO.Path]::GetFullPath($BuildDirectory)
$DistributionDirectory = [IO.Path]::GetFullPath($DistributionDirectory)
$RagRuntimeDirectory = [IO.Path]::GetFullPath($RagRuntimeDirectory)
$AnimationPackagesDirectory = [IO.Path]::GetFullPath($AnimationPackagesDirectory)
$WebView2SdkDirectory = [IO.Path]::GetFullPath($WebView2SdkDirectory)
$webView2Loader = Join-Path $WebView2SdkDirectory 'arm64\WebView2Loader.dll'
$webView2ImportLibrary = Join-Path $WebView2SdkDirectory 'arm64\WebView2Loader.dll.lib'
foreach ($required in @((Join-Path $WebView2SdkDirectory 'include\WebView2.h'), $webView2Loader, $webView2ImportLibrary)) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "Required ARM64 WebView2 SDK file missing: $required" }
}

if ($env:PROCESSOR_ARCHITECTURE -and $env:PROCESSOR_ARCHITECTURE -notin @('ARM64', 'ARM64EC')) {
    throw "Run this script in a native Windows ARM64 shell (reported $env:PROCESSOR_ARCHITECTURE)."
}

$runtimeFiles = @(
    'llama-server.exe', 'llama-server-impl.dll',
    'ggml-base.dll', 'ggml-cpu.dll', 'ggml-hexagon.dll', 'ggml-opencl.dll', 'ggml.dll',
    'libomp140.aarch64.dll', 'llama-common.dll', 'llama.dll', 'mtmd.dll',
    'libggml-htp.cat', 'libggml-htp-v73.so', 'libggml-htp-v75.so',
    'libggml-htp-v79.so', 'libggml-htp-v81.so', 'libggml-htp-v85.so'
)
foreach ($file in $runtimeFiles) {
    $path = Join-Path $SignedLlamaCppDirectory $file
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Signed llama.cpp runtime file missing: $path" }
}
$ragRuntimePython = Join-Path $RagRuntimeDirectory 'python.exe'
foreach ($relative in @(
        'rag-runtime.json',
        'Lib\site-packages\qai_appbuilder\__init__.py',
        'Lib\site-packages\qai_appbuilder\qnncontext.py',
        'Lib\site-packages\qai_appbuilder\libappbuilder.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnHtp.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnSystem.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnHtpPrepare.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnHtpNetRunExtensions.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnHtpV73Stub.dll',
        'Lib\site-packages\qai_appbuilder\libs\QnnHtpV81Stub.dll',
        'Lib\site-packages\qai_appbuilder\libs\libQnnHtpV73Skel.so',
        'Lib\site-packages\qai_appbuilder\libs\libQnnHtpV81Skel.so',
        'Lib\site-packages\numpy\__init__.py',
        'Lib\site-packages\tokenizers\__init__.py')) {
    if (-not (Test-Path -LiteralPath (Join-Path $RagRuntimeDirectory $relative) -PathType Leaf)) {
        throw "Local RAG runtime file missing: $(Join-Path $RagRuntimeDirectory $relative). Run windows\Stage-RagRuntime.py first."
    }
}
if (-not (Test-Path -LiteralPath $ragRuntimePython -PathType Leaf)) {
    throw "Local RAG Python runtime missing: $ragRuntimePython. Run windows\Stage-RagRuntime.py first."
}
foreach ($relative in @('matplotlib\__init__.py', 'numpy\__init__.py', 'PIL\__init__.py', 'contourpy\__init__.py', 'kiwisolver\__init__.py')) {
    if (-not (Test-Path -LiteralPath (Join-Path $AnimationPackagesDirectory $relative) -PathType Leaf)) {
        throw "Python animation dependency missing: $(Join-Path $AnimationPackagesDirectory $relative). Run uv pip install --native-tls --python `"$ragRuntimePython`" --target `"$AnimationPackagesDirectory`" matplotlib pillow."
    }
}
$ragBinding = Get-ChildItem -LiteralPath (Join-Path $RagRuntimeDirectory 'Lib\site-packages\qai_appbuilder') -Filter 'appbuilder.cp*-win_arm64.pyd' -File | Select-Object -First 1
if (-not $ragBinding) { throw 'Local RAG runtime has no ARM64 QNN AppBuilder binding.' }
$genieArtifacts = Get-ChildItem -LiteralPath (Join-Path $RagRuntimeDirectory 'Lib\site-packages\qai_appbuilder') -Force |
    Where-Object { $_.Name -match '^(Genie\.dll|geniebuilder|geniecontext\.py|QAIAppSvc\.exe)$' }
if ($genieArtifacts) { throw 'Local RAG runtime must be QNN-only and must not include Genie runtime files.' }
$ragRuntimeArchitecture = (& $ragRuntimePython -c 'import sysconfig; print(sysconfig.get_platform())' | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $ragRuntimeArchitecture -ne 'win-arm64') {
    throw "Local RAG runtime must use native Windows ARM64 Python; got '$ragRuntimeArchitecture'."
}

function Get-PeMachine([string]$Path) {
    $stream = [IO.File]::OpenRead($Path)
    try {
        if ($stream.Length -lt 64) { throw "Not a valid PE file: $Path" }
        $stream.Position = 0x3c
        $offsetBytes = New-Object byte[] 4
        if ($stream.Read($offsetBytes, 0, 4) -ne 4) { throw "Could not read PE header offset: $Path" }
        $peOffset = [BitConverter]::ToInt32($offsetBytes, 0)
        if ($peOffset -lt 0 -or ($peOffset + 6) -gt $stream.Length) { throw "Invalid PE header offset: $Path" }
        $stream.Position = $peOffset
        $header = New-Object byte[] 6
        if ($stream.Read($header, 0, 6) -ne 6 -or $header[0] -ne 0x50 -or $header[1] -ne 0x45 -or $header[2] -ne 0 -or $header[3] -ne 0) {
            throw "Invalid PE signature: $Path"
        }
        return [BitConverter]::ToUInt16($header, 4)
    } finally { $stream.Dispose() }
}
foreach ($file in Get-ChildItem -LiteralPath $SignedLlamaCppDirectory -File | Where-Object { $_.Extension -in @('.exe', '.dll') }) {
    $machine = Get-PeMachine $file.FullName
    if ($machine -ne 0xaa64) { throw "Expected ARM64 PE image, found machine 0x$('{0:X4}' -f $machine): $($file.FullName)" }
}
$catalog = Get-AuthenticodeSignature -FilePath (Join-Path $SignedLlamaCppDirectory 'libggml-htp.cat')
if ($catalog.Status -ne 'Valid') { throw "HTP catalog signature is not valid: $($catalog.Status) - $($catalog.StatusMessage)" }
if ($catalog.SignerCertificate.Subject -notmatch 'Microsoft Windows Hardware Compatibility Publisher') {
    throw "Unexpected HTP catalog signer: $($catalog.SignerCertificate.Subject)"
}

foreach ($required in @(
        (Join-Path $repoRoot 'serve.ps1'), (Join-Path $repoRoot 'index.html'),
        (Join-Path $repoRoot 'websearch.ps1'), (Join-Path $repoRoot 'workspace\python\spinref.py'), (Join-Path $repoRoot 'Memory'),
        (Join-Path $repoRoot 'skills'), (Join-Path $repoRoot 'rag'),
        (Join-Path $repoRoot 'data\qwen3.5-4b-delivery\models\ggml_Qwen3.5-4B-Q4_0-imatembd.gguf'),
        (Join-Path $repoRoot 'data\qwen3.5-4b-delivery\models\qwen35-4b-mmproj-f16.gguf'))) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Required path not found: $required" }
}
if (Test-Path -LiteralPath $DistributionDirectory) {
    $existingPackageItems = @(Get-ChildItem -LiteralPath $DistributionDirectory -Force -ErrorAction Stop)
    if ($existingPackageItems.Count -gt 0) {
        throw "Distribution directory is not empty; refusing to overwrite or accidentally include user models/data: $DistributionDirectory. Choose a fresh -DistributionDirectory."
    }
}

if (-not $VsDevCmd) {
    $vsRoots = @()
    if ($env:VSINSTALLDIR) { $vsRoots += $env:VSINSTALLDIR.TrimEnd('\') }
    $programFilesX86 = ${env:ProgramFiles(x86)}
    if (-not $programFilesX86) { $programFilesX86 = $env:ProgramFiles }
    $vswhere = Join-Path $programFilesX86 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (Test-Path $vswhere) { $vsRoots += (& $vswhere -all -products '*' -property installationPath) }
    $vsRoot = $vsRoots | Where-Object {
        (Test-Path (Join-Path $_ 'Common7\Tools\VsDevCmd.bat')) -and
        (Test-Path (Join-Path $_ 'VC\Tools\Llvm\ARM64\bin\clang-cl.exe'))
    } | Select-Object -First 1
    if (-not $vsRoot) { throw 'Visual Studio with ARM64 Clang was not found; install VS 2022 with ARM64 Clang/CMake/Ninja components.' }
    $VsDevCmd = Join-Path $vsRoot 'Common7\Tools\VsDevCmd.bat'
}
if (-not (Test-Path -LiteralPath $VsDevCmd)) { throw "VsDevCmd.bat not found: $VsDevCmd" }
$vsRoot = Split-Path (Split-Path (Split-Path $VsDevCmd -Parent) -Parent) -Parent
$compiler = Join-Path $vsRoot 'VC\Tools\Llvm\ARM64\bin\clang-cl.exe'
$ninja = Join-Path $vsRoot 'Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja\ninja.exe'
$cmake = (Get-Command cmake.exe -ErrorAction SilentlyContinue).Source
if (-not $cmake) { $cmake = Join-Path $vsRoot 'Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe' }
foreach ($tool in @($compiler, $ninja, $cmake)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Required build tool not found: $tool" }
}

# Build only the Win32 host; llama.cpp and HTP runtime binaries are the prebuilt signed set above.
$paths = @($VsDevCmd, $compiler, $ninja, $cmake, $SignedLlamaCppDirectory, $BuildDirectory,
    $DistributionDirectory, $RagRuntimeDirectory, $AnimationPackagesDirectory, $windowsDir, $WebView2SdkDirectory)
if ($paths | Where-Object { $_.Contains('"') -or $_.Contains('%') }) {
    throw 'Paths containing a quote or percent character are not supported in the cmd build runner.'
}
function CmdQuote([string]$value) { '"' + $value + '"' }
function CmdLine([string]$exe, [string[]]$arguments) {
    (CmdQuote $exe) + ' ' + (($arguments | ForEach-Object { CmdQuote ([string]$_) }) -join ' ')
}
$threads = [Math]::Max(1, [Environment]::ProcessorCount - 1)
$hostArgs = @('-S', $windowsDir, '-B', $BuildDirectory, '-G', 'Ninja',
    ('-DCMAKE_MAKE_PROGRAM=' + $ninja), '-DCMAKE_BUILD_TYPE=Release',
    ('-DCMAKE_CXX_COMPILER=' + $compiler), ('-DWebView2SdkDirectory=' + $WebView2SdkDirectory))
$tempRoot = 'C:\Temp\LocalLLMTest'
New-Item -ItemType Directory -Path $tempRoot -Force | Out-Null
$runner = Join-Path $tempRoot ('LocalLLMTest-host-build-' + [guid]::NewGuid().ToString('N') + '.cmd')
$commands = @(
    '@echo off', 'chcp 65001>nul', 'setlocal DisableDelayedExpansion',
    ('call ' + (CmdQuote $VsDevCmd) + ' -arch=arm64 -host_arch=arm64'),
    'if errorlevel 1 exit /b 1', (CmdLine $cmake $hostArgs), 'if errorlevel 1 exit /b 1',
    (CmdLine $cmake @('--build', $BuildDirectory, '--config', 'Release', '--parallel', [string]$threads)),
    'if errorlevel 1 exit /b 1', 'exit /b 0'
)
[IO.File]::WriteAllLines($runner, $commands, [Text.UTF8Encoding]::new($false))
try {
    Write-Host "Building the Windows GUI host in $BuildDirectory"
    & $env:ComSpec /d /s /c ('"' + $runner + '"')
    if ($LASTEXITCODE -ne 0) { throw "Windows host build failed with exit code $LASTEXITCODE" }
} finally { Remove-Item -LiteralPath $runner -Force -ErrorAction SilentlyContinue }

$hostExe = Join-Path $BuildDirectory 'LocalLLMTest-Windows.exe'
if (-not (Test-Path -LiteralPath $hostExe -PathType Leaf)) { throw "Build output missing: $hostExe" }
New-Item -ItemType Directory -Path $DistributionDirectory -Force | Out-Null
$workspaceRoot = Join-Path $DistributionDirectory 'workspace'
$workspacePythonTarget = Join-Path $workspaceRoot 'python'
New-Item -ItemType Directory -Path $workspacePythonTarget -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $workspaceRoot 'output') -Force | Out-Null
Copy-Item -LiteralPath (Join-Path $repoRoot 'workspace\python\spinref.py') -Destination $workspacePythonTarget
Copy-Item -LiteralPath $hostExe -Destination $DistributionDirectory
Copy-Item -LiteralPath $webView2Loader -Destination $DistributionDirectory
foreach ($file in $runtimeFiles) {
    Copy-Item -LiteralPath (Join-Path $SignedLlamaCppDirectory $file) -Destination $DistributionDirectory
}
foreach ($file in @('serve.ps1', 'index.html', 'websearch.ps1', 'python_animation_runner.py')) {
    Copy-Item -LiteralPath (Join-Path $repoRoot $file) -Destination $DistributionDirectory
}
$ragRuntimeTarget = Join-Path $DistributionDirectory 'runtime\rag-python'
New-Item -ItemType Directory -Path $ragRuntimeTarget -Force | Out-Null
Get-ChildItem -LiteralPath $RagRuntimeDirectory -Force | Copy-Item -Destination $ragRuntimeTarget -Recurse
$animationPackagesTarget = Join-Path $DistributionDirectory 'runtime\python-animation-packages'
New-Item -ItemType Directory -Path $animationPackagesTarget -Force | Out-Null
Get-ChildItem -LiteralPath $AnimationPackagesDirectory -Force | Copy-Item -Destination $animationPackagesTarget -Recurse
# The shared HTML still probes GenieX's /v1/ root and carries Start.bat messaging.
# llama.cpp returns 404 at /v1/; /health is its supported liveness endpoint.
$webIndex = Join-Path $DistributionDirectory 'index.html'
$indexHtml = [IO.File]::ReadAllText($webIndex, [Text.Encoding]::UTF8)
$oldProbe = "probe('/v1/', PROBE_TIMEOUT_MS)"
if (-not $indexHtml.Contains($oldProbe)) { throw 'Windows WebUI probe source changed; review its endpoint before packaging.' }
$indexHtml = $indexHtml.Replace($oldProbe, "probe('/health', PROBE_TIMEOUT_MS)")
$indexHtml = $indexHtml.Replace('GenieX 服务没有运行', 'llama.cpp 服务无法连接')
$indexHtml = $indexHtml.Replace('GenieX Server 窗口', 'llama.cpp 服务日志')
$indexHtml = $indexHtml.Replace('Start.bat', 'Windows 启动器')
$indexHtml = $indexHtml.Replace('请检查模型名(格式 <code>repo:精度</code>),或用 <code>geniex pull</code> 下载。', '请在 Windows 启动器中选择有效的本地 GGUF 模型。')
$indexHtml = $indexHtml.Replace('服务端(GenieX v0.9.1)', 'llama.cpp 服务端')
$indexHtml = $indexHtml.Replace('页面服务返回的配置里没有 vit_compute。不带它, GenieX 会把视觉编码器放到第二个 NPU 会话 HTP1(会卡死或崩溃)。', '页面服务返回的配置里没有 vit_compute。请检查 Windows 启动器的模型参数。')
$indexHtml = $indexHtml.Replace('Local LLM 连接中断:GenieX 服务没有响应(可能已关闭或崩溃)。', 'Local LLM 连接中断:llama.cpp 服务没有响应(可能已关闭或崩溃)。')
[IO.File]::WriteAllText($webIndex, $indexHtml, [Text.UTF8Encoding]::new($true))
foreach ($dir in @('Memory', 'skills')) {
    Copy-Item -LiteralPath (Join-Path $repoRoot $dir) -Destination (Join-Path $DistributionDirectory $dir) -Recurse
}
. (Join-Path $windowsDir 'Apply-WebUiOverlay.ps1')
Apply-WindowsWebUiOverlay `
    -WebIndexPath $webIndex `
    -HistorySkillPath (Join-Path $DistributionDirectory 'skills\history24-search\SKILL.md')
# Package the default Qwen 3.5 model and matching vision projector beside the app.
$modelSource = Join-Path $repoRoot 'data\qwen3.5-4b-delivery\models'
$modelTarget = Join-Path $DistributionDirectory 'models'
New-Item -ItemType Directory -Path $modelTarget -Force | Out-Null
foreach ($file in @('ggml_Qwen3.5-4B-Q4_0-imatembd.gguf', 'qwen35-4b-mmproj-f16.gguf')) {
    Copy-Item -LiteralPath (Join-Path $modelSource $file) -Destination $modelTarget
}

# Package the existing RAG indexes and the query-time encoder assets; chat DBs remain excluded.
$ragTarget = Join-Path $DistributionDirectory 'rag'
New-Item -ItemType Directory -Path $ragTarget -Force | Out-Null
Get-ChildItem -LiteralPath (Join-Path $repoRoot 'rag') -Filter '*.py' -File | Copy-Item -Destination $ragTarget
$dataTarget = Join-Path $DistributionDirectory 'data'
New-Item -ItemType Directory -Path $dataTarget -Force | Out-Null
$historySource = Join-Path $repoRoot 'data\ershisi'
$historyTarget = Join-Path $dataTarget 'ershisi'
$historyFiles = @('ershisi.db', 'embeddings.npy', 'bge-small-zh-v1.5.onnx')
foreach ($file in $historyFiles) {
    $source = Join-Path $historySource $file
    if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Required history RAG asset missing: $source" }
}
foreach ($directory in @('npu', 'tokenizer')) {
    $source = Join-Path $historySource $directory
    if (-not (Test-Path -LiteralPath $source -PathType Container)) { throw "Required history RAG directory missing: $source" }
}
New-Item -ItemType Directory -Path $historyTarget -Force | Out-Null
foreach ($file in $historyFiles) { Copy-Item -LiteralPath (Join-Path $historySource $file) -Destination $historyTarget }
foreach ($directory in @('npu', 'tokenizer')) { Copy-Item -LiteralPath (Join-Path $historySource $directory) -Destination $historyTarget -Recurse }
$biographySource = Join-Path $repoRoot 'data\Biographies'
$biographyTarget = Join-Path $dataTarget 'Biographies'
$biographyFiles = @('Biographies.db', 'embeddings.npy', 'metadata.json')
foreach ($file in $biographyFiles) {
    $source = Join-Path $biographySource $file
    if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Required biography RAG asset missing: $source" }
}
New-Item -ItemType Directory -Path $biographyTarget -Force | Out-Null
foreach ($file in $biographyFiles) { Copy-Item -LiteralPath (Join-Path $biographySource $file) -Destination $biographyTarget }
New-Item -ItemType Directory -Path (Join-Path $DistributionDirectory 'logs') -Force | Out-Null

$server = Join-Path $DistributionDirectory 'llama-server.exe'
$previousErrorActionPreference = $ErrorActionPreference
try {
    # Some PowerShell hosts surface native stderr as NativeCommandError when preference is Stop.
    $ErrorActionPreference = 'Continue'
    $versionOutput = & $server --version 2>&1
    $versionExitCode = $LASTEXITCODE
    $helpOutput = & $server --help 2>&1 | Out-String
    $helpExitCode = $LASTEXITCODE
} finally { $ErrorActionPreference = $previousErrorActionPreference }
if ($versionExitCode -ne 0) { throw "Packaged llama-server failed its --version check: $($versionOutput -join ' ')" }
if ($helpExitCode -ne 0 -or $helpOutput -notmatch '--device' -or $helpOutput -notmatch '--n-gpu-layers') {
    throw 'Packaged llama-server is missing the required HTP device/layer options.'
}
Write-Host "Signed llama.cpp runtime: $($versionOutput -join ' ')"
Write-Host "HTP catalog signer: $($catalog.SignerCertificate.Subject)"
Write-Host "Portable package ready: $DistributionDirectory"
Write-Host 'History and biography RAG indexes and default Qwen 3.5 GGUF/mmproj models were copied; chat DBs were not copied.'
