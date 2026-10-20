@echo off
Title LMTest
setlocal
cd /d "%~dp0"

rem ===== Settings =====
set "MODEL_REPO=unsloth/Qwen3.5-4B-GGUF"
set "PRECISION=Q4_0"
set "MODEL_ID=%MODEL_REPO%:%PRECISION%"
set "API_PORT=18181"
set "WEB_PORT=18690"
set "NCTX=16384"
rem Device for the vision encoder (mmproj). Must be a real ggml device name: HTP0 (share the text model's NPU session).
rem Leave empty for GenieX's default (a 2nd NPU session HTP1), which hangs/crashes on image input in v0.9.1.
set "VIT_COMPUTE=HTP0"
rem ====================

set "GENIEX=geniex"
where geniex >nul 2>&1
if not errorlevel 1 goto have_geniex
if exist "%LOCALAPPDATA%\GenieX CLI\geniex.exe" (
    set "GENIEX=%LOCALAPPDATA%\GenieX CLI\geniex.exe"
    goto have_geniex
)
echo [ERROR] geniex not found. Install GenieX CLI first.
pause
exit /b 1

:have_geniex
echo [1/4] Checking model %MODEL_ID% ...
"%GENIEX%" list --skip-update 2>nul | findstr /C:"%MODEL_REPO%" >nul
if not errorlevel 1 (
    echo       Cached.
    goto start_api
)
echo       Not cached, downloading ^(about 3.6 GB^) ...
"%GENIEX%" pull %MODEL_ID% --model-type vlm --skip-update
if errorlevel 1 (
    echo [ERROR] Model download failed.
    pause
    exit /b 1
)

:start_api
echo [2/4] Starting GenieX server on 127.0.0.1:%API_PORT% ...
netstat -ano | findstr /R /C:":%API_PORT% .*LISTENING" >nul
if not errorlevel 1 (
    echo       Already running, reusing it.
    goto warmup
)
if not exist "%~dp0logs" mkdir "%~dp0logs"
start "GenieX Server" powershell -NoProfile -Command "$env:GENIEX_LOG='debug'; & '%GENIEX%' serve --skip-update --verbose --host 127.0.0.1:%API_PORT% --keepalive 86400 2>&1 | & '%~dp0watch-geniex.ps1' -LogFile '%~dp0logs\geniex.log'"
set /a TRIES=0

:wait_api
curl.exe -s -o nul --max-time 2 http://127.0.0.1:%API_PORT%/v1/models
if not errorlevel 1 goto warmup
set /a TRIES+=1
if %TRIES% GEQ 30 (
    echo [ERROR] GenieX server did not come up.
    pause
    exit /b 1
)
timeout /t 1 /nobreak >nul
goto wait_api

:warmup
echo [3/4] Loading the model into memory ^(first time takes 10-60 s^) ...
curl.exe -s -o nul --max-time 600 -X POST http://127.0.0.1:%API_PORT%/v1/chat/completions -H "Content-Type: application/json" -d "{\"model\":\"%MODEL_ID%\",\"nctx\":%NCTX%,\"vit_compute\":\"%VIT_COMPUTE%\",\"messages\":[{\"role\":\"system\",\"content\":\"warmup\"}]}"
if errorlevel 1 echo       Warm-up failed; the model will load on the first message instead.

echo [4/4] Starting WebUI on 127.0.0.1:%WEB_PORT% ...
netstat -ano | findstr /R /C:":%WEB_PORT% .*LISTENING" >nul
if not errorlevel 1 (
    echo       Already running, reusing it.
    goto done
)
start "LocalLLMTest WebUI" powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0serve.ps1" -Port %WEB_PORT% -Model "%MODEL_ID%" -Api "http://127.0.0.1:%API_PORT%" -Nctx %NCTX% -VitCompute "%VIT_COMPUTE%"
timeout /t 2 /nobreak >nul

:done
echo.
echo Ready:  http://127.0.0.1:%WEB_PORT%/
echo Stop:   close the "GenieX Server" and "LocalLLMTest WebUI" windows.
if /i not "%~1"=="nobrowser" start "" "http://127.0.0.1:%WEB_PORT%/"
endlocal
