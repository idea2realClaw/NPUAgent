@echo off
rem Rebuild the NPU (QNN HTP context binary) encoders for bge-small-zh-v1.5 and copy them to data\ershisi\npu.
rem Needs: QAIRT (qairt_env.json), model-builder scripts, and data\config\host_arch = arm64 in the QAIModelBuilder install
rem (without it run_pipeline.py treats this x64-emulated venv as an x64 host and emits a CPU-backend binary).
setlocal
set "HERE=%~dp0"
set "PROJ=%HERE%.."
rem MODEL_BUILDER_SCRIPTS must point to the QAIModelBuilder model-builder\scripts directory.
rem Example: set MODEL_BUILDER_SCRIPTS=D:\tools\QAIModelBuilder\versions\3.2.0\factory\chat_features\model-builder\scripts
if "%MODEL_BUILDER_SCRIPTS%"=="" (
    echo [ERROR] MODEL_BUILDER_SCRIPTS is not set. Point it to the QAIModelBuilder model-builder\scripts directory.
    exit /b 1
)
set "MB=%MODEL_BUILDER_SCRIPTS%"
set "X64=%LOCALAPPDATA%\QAIModelBuilder\envs\.venv_x64_310\Scripts\python.exe"
set "BGE=%BGE_MODEL%"
if "%BGE%"=="" set "BGE=C:\Temp\ershisi\model"
set "WS=C:\WoS_AI"

call :one 8 128
call :one 8 384
call :one 8 512
call :one 1 64
echo Done. Binaries in %PROJ%\data\ershisi\npu
exit /b 0

:one
set "B=%1"
set "S=%2"
set "N=bge_small_zh_b%B%_s%S%"
set "D=%WS%\%N%"
mkdir "%D%\output" 2>nul
"%X64%" "%HERE%export_bge_npu.py" --model "%BGE%" --out "%D%\%N%.onnx" --batch %B% --seq %S% || exit /b 1
python "%MB%\run_pipeline.py" --model "%D%\%N%.onnx" --output "%D%\output" --precision fp16 || exit /b 1
mkdir "%PROJ%\data\ershisi\npu" 2>nul
copy /Y "%D%\output\%N%_fp16.bin" "%PROJ%\data\ershisi\npu\%N%_fp16.bin" >nul
exit /b 0
