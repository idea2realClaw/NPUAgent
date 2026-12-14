#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <windows.h>
#include <commdlg.h>
#include <shellapi.h>
#include <winhttp.h>
#include <objbase.h>
#include <wrl.h>
#include <WebView2.h>
#include <string>
#include <vector>
#include <filesystem>
#include <sstream>
#include <iomanip>
#include <ctime>
#include <iterator>
#include <cwctype>

#if !defined(_M_ARM64) && !defined(__aarch64__)
#error This launcher must be compiled for Windows ARM64.
#endif

#pragma comment(lib, "comdlg32.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "winhttp.lib")
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "ole32.lib")

namespace fs = std::filesystem;
using Microsoft::WRL::Callback;
using Microsoft::WRL::ComPtr;
namespace {
constexpr UINT TIMER_POLL = 1;
constexpr int IDI_APP_ICON = 101;
constexpr UINT WEB_PORT = 18690, API_PORT = 18182;
constexpr ULONGLONG STARTUP_TIMEOUT_MS = 20ULL * 60ULL * 1000ULL;
constexpr wchar_t LOCAL_UI_URL[] = L"http://127.0.0.1:18690/";
constexpr wchar_t BOOTSTRAP_UI_URL[] = L"https://localllmtest.local/index.html";
constexpr wchar_t DEFAULT_MODEL_FILENAME[] = L"ggml_Qwen3.5-4B-Q4_0-imatembd.gguf";
constexpr wchar_t DEFAULT_MMPROJ_FILENAME[] = L"qwen35-4b-mmproj-f16.gguf";
constexpr wchar_t DEFAULT_CONTEXT[] = L"32000";

HWND g_window = nullptr;
HANDLE g_job = nullptr, g_engine = nullptr, g_web = nullptr;
ULONGLONG g_started = 0;
bool g_engineReady = false, g_webReady = false, g_running = false;
bool g_comInitialized = false, g_controllerReady = false, g_scriptReady = false, g_uiVisible = false;
bool g_bootstrapUiVisible = false, g_localUiNavigationRequested = false;
std::wstring g_root, g_status = L"Choose a GGUF model to begin. Chat and settings will appear here.";
std::wstring g_modelPath, g_mmprojPath, g_context = DEFAULT_CONTEXT;
ComPtr<ICoreWebView2Environment> g_environment;
ComPtr<ICoreWebView2Controller> g_controller;
ComPtr<ICoreWebView2> g_webview;
EventRegistrationToken g_messageToken{}, g_navigationToken{};
bool g_messageHandlerRegistered = false, g_navigationHandlerRegistered = false;

std::wstring ExeDirectory() {
    std::wstring path(32768, L'\0');
    DWORD size = GetModuleFileNameW(nullptr, path.data(), static_cast<DWORD>(path.size()));
    if (!size || size >= path.size()) return L".";
    path.resize(size);
    return fs::path(path).parent_path().wstring();
}
std::wstring QuoteArg(const std::wstring& s) {
    // CommandLineToArgvW-compatible escaping; keeps spaces, backslashes and quotes intact.
    std::wstring out = L"\"";
    size_t slashes = 0;
    for (wchar_t c : s) {
        if (c == L'\\') { ++slashes; continue; }
        if (c == L'\"') { out.append(slashes * 2 + 1, L'\\'); out += c; slashes = 0; continue; }
        out.append(slashes, L'\\'); slashes = 0; out += c;
    }
    out.append(slashes * 2, L'\\');
    out += L'\"';
    return out;
}
std::wstring Timestamp() {
    std::time_t now = std::time(nullptr); std::tm tm{};
    localtime_s(&tm, &now);
    std::wostringstream s; s << std::put_time(&tm, L"%Y%m%d-%H%M%S"); return s.str();
}
std::wstring JsonQuote(const std::wstring& value) {
    std::wstring out = L"\"";
    for (wchar_t c : value) {
        switch (c) {
        case L'\"': out += L"\\\""; break;
        case L'\\': out += L"\\\\"; break;
        case L'\b': out += L"\\b"; break;
        case L'\f': out += L"\\f"; break;
        case L'\n': out += L"\\n"; break;
        case L'\r': out += L"\\r"; break;
        case L'\t': out += L"\\t"; break;
        default:
            if (c < 0x20) {
                wchar_t escaped[7]{}; swprintf_s(escaped, L"\\u%04x", static_cast<unsigned>(c)); out += escaped;
            } else out += c;
        }
    }
    out += L'\"';
    return out;
}
int HexDigit(wchar_t c) {
    if (c >= L'0' && c <= L'9') return c - L'0';
    if (c >= L'a' && c <= L'f') return c - L'a' + 10;
    if (c >= L'A' && c <= L'F') return c - L'A' + 10;
    return -1;
}
std::wstring JsonStringField(const std::wstring& json, const wchar_t* field) {
    const std::wstring marker = L"\"" + std::wstring(field) + L"\"";
    size_t pos = json.find(marker);
    if (pos == std::wstring::npos) return {};
    pos = json.find(L':', pos + marker.size());
    if (pos == std::wstring::npos) return {};
    ++pos;
    while (pos < json.size() && iswspace(json[pos])) ++pos;
    if (pos >= json.size() || json[pos++] != L'\"') return {};
    std::wstring value;
    while (pos < json.size()) {
        wchar_t c = json[pos++];
        if (c == L'\"') return value;
        if (c != L'\\') { value += c; continue; }
        if (pos >= json.size()) return {};
        c = json[pos++];
        switch (c) {
        case L'\"': value += L'\"'; break;
        case L'\\': value += L'\\'; break;
        case L'/': value += L'/'; break;
        case L'b': value += L'\b'; break;
        case L'f': value += L'\f'; break;
        case L'n': value += L'\n'; break;
        case L'r': value += L'\r'; break;
        case L't': value += L'\t'; break;
        case L'u': {
            if (pos + 4 > json.size()) return {};
            unsigned code = 0;
            for (int i = 0; i < 4; ++i) { int digit = HexDigit(json[pos++]); if (digit < 0) return {}; code = code * 16 + static_cast<unsigned>(digit); }
            value += static_cast<wchar_t>(code); break;
        }
        default: return {};
        }
    }
    return {};
}
bool PortAvailable(unsigned short port) {
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return false;
    sockaddr_in addr{}; addr.sin_family = AF_INET; addr.sin_port = htons(port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bool ok = bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0;
    closesocket(s); return ok;
}
bool HttpOk(unsigned short port, const wchar_t* path) {
    HINTERNET session = WinHttpOpen(L"LocalLLMTest Windows Host/1.0", WINHTTP_ACCESS_TYPE_NO_PROXY,
                                    WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0);
    if (!session) return false;
    WinHttpSetTimeouts(session, 300, 300, 450, 450);
    HINTERNET connection = WinHttpConnect(session, L"127.0.0.1", port, 0);
    HINTERNET request = connection ? WinHttpOpenRequest(connection, L"GET", path, nullptr,
        WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, 0) : nullptr;
    bool ok = false;
    if (request && WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0,
                                      WINHTTP_NO_REQUEST_DATA, 0, 0, 0) && WinHttpReceiveResponse(request, nullptr)) {
        DWORD status = 0, bytes = sizeof(status);
        ok = WinHttpQueryHeaders(request, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                                 WINHTTP_HEADER_NAME_BY_INDEX, &status, &bytes, WINHTTP_NO_HEADER_INDEX) && status == 200;
    }
    if (request) WinHttpCloseHandle(request);
    if (connection) WinHttpCloseHandle(connection);
    WinHttpCloseHandle(session); return ok;
}
HANDLE NewJob() {
    HANDLE job = CreateJobObjectW(nullptr, nullptr);
    if (!job) return nullptr;
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION info{};
    info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, &info, sizeof(info))) {
        CloseHandle(job); return nullptr;
    }
    return job;
}
HANDLE Launch(const std::wstring& exe, const std::wstring& args, const std::wstring& logPath) {
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE log = CreateFileW(logPath.c_str(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
        &sa, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (log == INVALID_HANDLE_VALUE) return nullptr;
    SetFilePointer(log, 0, nullptr, FILE_END);
    STARTUPINFOW si{}; si.cb = sizeof(si); si.dwFlags = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE; si.hStdOutput = log; si.hStdError = log;
    HANDLE nul = CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    si.hStdInput = nul == INVALID_HANDLE_VALUE ? nullptr : nul;
    std::wstring command = QuoteArg(exe) + L" " + args;
    std::vector<wchar_t> mutableCommand(command.begin(), command.end()); mutableCommand.push_back(L'\0');
    PROCESS_INFORMATION pi{};
    BOOL created = CreateProcessW(exe.c_str(), mutableCommand.data(), nullptr, nullptr, TRUE,
        CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP | CREATE_SUSPENDED, nullptr, g_root.c_str(), &si, &pi);
    CloseHandle(log); if (nul != INVALID_HANDLE_VALUE) CloseHandle(nul);
    if (!created) return nullptr;
    if (!AssignProcessToJobObject(g_job, pi.hProcess)) {
        TerminateProcess(pi.hProcess, 1); CloseHandle(pi.hThread); CloseHandle(pi.hProcess); return nullptr;
    }
    ResumeThread(pi.hThread); CloseHandle(pi.hThread);
    return pi.hProcess;
}
void PushHostStatus() {
    if (!g_webview || !g_uiVisible) return;
    const std::wstring message = L"{\"type\":\"host-status\",\"message\":" + JsonQuote(g_status) +
        (g_running ? L",\"running\":true" : L",\"running\":false") +
        L",\"model\":" + JsonQuote(g_modelPath) + L",\"mmproj\":" + JsonQuote(g_mmprojPath) +
        L",\"context\":" + JsonQuote(g_context) + L"}";
    g_webview->PostWebMessageAsJson(message.c_str());
}
void SetStatus(const std::wstring& value) { g_status = value; PushHostStatus(); }
std::wstring PlaceholderHtml(const std::wstring& message) {
    return L"<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>"
        L"html,body{height:100%;margin:0;background:#0f1117;color:#e8eaf6;font:16px 'Segoe UI',sans-serif}"
        L"body{display:grid;place-items:center}.card{text-align:center;padding:32px;max-width:700px}.title{font-size:28px;font-weight:700;margin-bottom:12px}.text{color:#aab0cc;line-height:1.6}</style></head>"
        L"<body><div class=\"card\"><div class=\"title\">LocalLLMTest</div><div class=\"text\">" + message +
        L"<br><br>The complete chat UI will appear here when the local services are ready.</div></div></body></html>";
}
void ShowPlaceholder(const std::wstring& message) {
    g_uiVisible = false; g_bootstrapUiVisible = false;
    if (g_webview) g_webview->NavigateToString(PlaceholderHtml(message).c_str());
}
void NavigateToBootstrapUi() {
    if (!g_webview || !g_controllerReady || !g_scriptReady) return;
    ComPtr<ICoreWebView2_3> webview3;
    HRESULT hr = g_webview.As(&webview3);
    if (FAILED(hr)) {
        ShowPlaceholder(L"This WebView2 Runtime is too old to load the local settings view.");
        return;
    }
    hr = webview3->SetVirtualHostNameToFolderMapping(L"localllmtest.local", g_root.c_str(), COREWEBVIEW2_HOST_RESOURCE_ACCESS_KIND_ALLOW);
    if (FAILED(hr)) {
        ShowPlaceholder(L"Could not map the packaged WebUI into the embedded view.");
        return;
    }
    g_bootstrapUiVisible = true; g_uiVisible = true; g_localUiNavigationRequested = false;
    hr = g_webview->Navigate(BOOTSTRAP_UI_URL);
    if (FAILED(hr)) ShowPlaceholder(L"Could not open the packaged WebUI settings view.");
}
void NavigateToLocalUi() {
    if (!g_webview || !g_controllerReady || !g_scriptReady || !g_running || !g_engineReady || !g_webReady || g_localUiNavigationRequested) return;
    g_localUiNavigationRequested = true;
    g_bootstrapUiVisible = false;
    g_uiVisible = true;
    HRESULT hr = g_webview->Navigate(LOCAL_UI_URL);
    if (FAILED(hr)) {
        g_localUiNavigationRequested = false;
        g_uiVisible = false;
        ShowPlaceholder(L"The embedded WebView2 could not navigate to the local Web UI.");
    }
}
void LayoutWebView() {
    if (!g_controller) return;
    RECT bounds{}; GetClientRect(g_window, &bounds);
    g_controller->put_Bounds(bounds);
}
void SendBrowseResult(const std::wstring& field, const std::wstring& path) {
    if (!g_webview || !g_uiVisible) return;
    std::wstring message = L"{\"type\":\"browse-result\",\"field\":" + JsonQuote(field) + L",\"path\":" + JsonQuote(path) + L"}";
    g_webview->PostWebMessageAsJson(message.c_str());
}
void BrowseForModel(bool mmproj) {
    wchar_t file[32768]{};
    OPENFILENAMEW ofn{}; ofn.lStructSize = sizeof(ofn); ofn.hwndOwner = g_window;
    ofn.lpstrFilter = mmproj ? L"Multimodal projector (*.gguf)\0*.gguf\0All files (*.*)\0*.*\0\0"
                             : L"GGUF model (*.gguf)\0*.gguf\0All files (*.*)\0*.*\0\0";
    ofn.lpstrFile = file; ofn.nMaxFile = static_cast<DWORD>(std::size(file));
    ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;
    ofn.lpstrTitle = mmproj ? L"Select matching mmproj GGUF (optional)" : L"Select model GGUF";
    if (GetOpenFileNameW(&ofn)) SendBrowseResult(mmproj ? L"mmproj" : L"model", file);
}
void Cleanup() {
    KillTimer(g_window, TIMER_POLL);
    if (g_job) { TerminateJobObject(g_job, 0); CloseHandle(g_job); g_job = nullptr; }
    if (g_engine) { CloseHandle(g_engine); g_engine = nullptr; }
    if (g_web) { CloseHandle(g_web); g_web = nullptr; }
    g_running = g_engineReady = g_webReady = false;
    PushHostStatus();
}
void Fail(const std::wstring& message) {
    Cleanup(); SetStatus(message); NavigateToBootstrapUi();
    MessageBoxW(g_window, message.c_str(), L"LocalLLMTest could not start", MB_OK | MB_ICONERROR);
}

void StartHost(const std::wstring& modelText, const std::wstring& mmprojText, const std::wstring& contextText) {
    if (g_running) return;
    const fs::path model(modelText);
    const fs::path mmproj(mmprojText);
    int context = 0;
    try { context = std::stoi(contextText); } catch (...) { context = 0; }
    if (model.empty() || !fs::is_regular_file(model)) { SetStatus(L"Choose an existing model GGUF file before loading."); return; }
    if (context < 512 || context > 131072) { SetStatus(L"Context must be between 512 and 131072 tokens."); return; }
    if (!mmproj.empty() && !fs::is_regular_file(mmproj)) { SetStatus(L"The selected mmproj file does not exist."); return; }
    g_modelPath = model.wstring(); g_mmprojPath = mmproj.wstring(); g_context = std::to_wstring(context);
    if (!PortAvailable(API_PORT) || !PortAvailable(WEB_PORT)) {
        SetStatus(L"Required loopback port 18182 or 18690 is in use. Stop the conflicting service and retry."); return;
    }
    fs::path server = fs::path(g_root) / L"llama-server.exe";
    if (!fs::is_regular_file(server)) { SetStatus(L"llama-server.exe is missing from this package."); return; }
    fs::path logs = fs::path(g_root) / L"logs";
    std::error_code ec; fs::create_directories(logs, ec);
    if (ec) { SetStatus(L"Cannot create the local logs folder."); return; }
    std::wstring stamp = Timestamp();
    fs::path engineLog = logs / (L"engine-" + stamp + L".log");
    fs::path webLog = logs / (L"web-" + stamp + L".log");
    g_job = NewJob();
    if (!g_job) { SetStatus(L"Could not create a process cleanup job."); return; }
    if (!SetEnvironmentVariableW(L"GGML_HEXAGON_DEVICES", L"HTP0")) {
        Cleanup(); SetStatus(L"Could not enforce GGML_HEXAGON_DEVICES=HTP0."); return;
    }
    std::wstring alias = model.stem().wstring();
    std::wstring engineArgs = L"-m " + QuoteArg(model.wstring()) + L" -c " + std::to_wstring(context) +
        L" --parallel 1 --threads 4 --jinja --no-webui --host 127.0.0.1 --port 18182"
        L" --device HTP0 --n-gpu-layers all --fit off --alias " + QuoteArg(alias);
    if (!mmproj.empty()) engineArgs += L" --mmproj " + QuoteArg(mmproj.wstring());
    g_engine = Launch(server.wstring(), engineArgs, engineLog.wstring());
    if (!g_engine) { Cleanup(); SetStatus(L"Failed to launch llama-server.exe. Check the package and engine log."); return; }
    fs::path powershell;
    wchar_t systemDir[32768]{}; UINT n = GetSystemDirectoryW(systemDir, static_cast<UINT>(std::size(systemDir)));
    powershell = fs::path(std::wstring(systemDir, n)) / L"WindowsPowerShell" / L"v1.0" / L"powershell.exe";
    fs::path serve = fs::path(g_root) / L"serve.ps1";
    if (!fs::is_regular_file(powershell) || !fs::is_regular_file(serve)) {
        Cleanup(); SetStatus(L"Windows PowerShell or serve.ps1 is missing from this package."); return;
    }
    std::wstring webArgs = L"-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File " + QuoteArg(serve.wstring()) +
        L" -Port 18690 -Model " + QuoteArg(alias) + L" -Api http://127.0.0.1:18182 -Nctx " + std::to_wstring(context) + L" -VitCompute HTP0";
    g_web = Launch(powershell.wstring(), webArgs, webLog.wstring());
    if (!g_web) { Cleanup(); SetStatus(L"Failed to launch serve.ps1. See the package-local web log."); return; }
    g_started = GetTickCount64(); g_engineReady = g_webReady = false; g_running = true;
    SetStatus(L"Starting HTP0 model; waiting for engine health and local Web UI. Engine log: logs\\engine-" + stamp + L".log");
    SetTimer(g_window, TIMER_POLL, 1000, nullptr);
}
bool StartDefaultModel() {
    const fs::path model = fs::path(g_root) / L"models" / DEFAULT_MODEL_FILENAME;
    const fs::path mmproj = fs::path(g_root) / L"models" / DEFAULT_MMPROJ_FILENAME;
    std::error_code modelError, mmprojError;
    if (!fs::is_regular_file(model, modelError) || !fs::is_regular_file(mmproj, mmprojError)) {
        SetStatus(L"The configured default model or mmproj file is missing. Select the files to load manually.");
        return false;
    }
    StartHost(model.wstring(), mmproj.wstring(), DEFAULT_CONTEXT);
    return g_running;
}
void Poll() {
    if (!g_running) return;
    if (WaitForSingleObject(g_engine, 0) == WAIT_OBJECT_0) { Fail(L"llama-server.exe exited before the model became ready. See logs\\engine-*.log."); return; }
    if (WaitForSingleObject(g_web, 0) == WAIT_OBJECT_0) { Fail(L"The Web UI service exited during startup. See logs\\web-*.log."); return; }
    if (!g_engineReady) g_engineReady = HttpOk(API_PORT, L"/health");
    if (!g_webReady) g_webReady = HttpOk(WEB_PORT, L"/config.json");
    if (g_engineReady && g_webReady) {
        if (!g_localUiNavigationRequested) {
            SetStatus(L"Ready — HTP0 selected; all model layers requested on HTP. Chat is embedded in this window.");
            NavigateToLocalUi();
        }
        return;
    }
    if (GetTickCount64() - g_started > STARTUP_TIMEOUT_MS) { Fail(L"Startup timed out after 20 minutes. See the latest engine and web logs."); return; }
    SetStatus(std::wstring(L"Starting… llama-server health: ") + (g_engineReady ? L"ready" : L"loading") +
        L"; Web UI: " + (g_webReady ? L"ready" : L"waiting") + L". HTP init failure stops loading; unsupported ops may still be scheduled on CPU.");
}

const wchar_t kBridgeScript[] = LR"JS((()=>{
  const expected='http://127.0.0.1:18690';
  const bootstrap='https://localllmtest.local';
  if(location.origin!==expected&&location.origin!==bootstrap)return;
  const post=o=>window.chrome.webview.postMessage(JSON.stringify(o));
  window.chrome.webview.addEventListener('message',e=>{
    const m=e.data||{};
    if(m.type==='browse-result'){const el=document.getElementById(m.field==='mmproj'?'llmt-mmproj':'llmt-model');if(el)el.value=m.path||'';}
    if(m.type==='host-status'){
      const s=document.getElementById('llmt-host-status');if(s)s.textContent=m.message||'';
      const model=document.getElementById('llmt-model');if(model&&typeof m.model==='string')model.value=m.model;
      const mmproj=document.getElementById('llmt-mmproj');if(mmproj&&typeof m.mmproj==='string')mmproj.value=m.mmproj;
      const context=document.getElementById('llmt-context');if(context&&m.context)context.value=m.context;
      const running=!!m.running;
      for(const id of ['llmt-model','llmt-mmproj','llmt-context','llmt-browse-model','llmt-browse-mmproj','llmt-load']){const el=document.getElementById(id);if(el)el.disabled=running;}
      const stop=document.getElementById('llmt-stop');if(stop)stop.disabled=!running;
    }
  });
  function install(){
    const host=document.querySelector('.sidebar-content');
    if(!host){setTimeout(install,80);return;}
    if(document.getElementById('llmt-launcher'))return;
    const card=document.createElement('section');card.className='side-card';card.id='llmt-launcher';
    card.innerHTML='<div class="side-card-title">Windows HTP model</div>'+
      '<div class="field"><label for="llmt-model">Model GGUF</label><div style="display:flex;gap:6px"><input id="llmt-model" type="text" autocomplete="off" style="min-width:0;flex:1"><button id="llmt-browse-model" type="button">Browse</button></div></div>'+
      '<div class="field"><label for="llmt-mmproj">Matching mmproj GGUF (optional)</label><div style="display:flex;gap:6px"><input id="llmt-mmproj" type="text" autocomplete="off" style="min-width:0;flex:1"><button id="llmt-browse-mmproj" type="button">Browse</button></div></div>'+
      '<div class="field"><label for="llmt-context">Context tokens</label><input id="llmt-context" type="number" min="512" max="131072" step="512" value="32000"></div>'+
      '<div class="button-row"><button id="llmt-load" class="primary" type="button">Load / Start</button><button id="llmt-stop" type="button" disabled>Stop</button></div>'+
      '<div id="llmt-host-status" role="status" style="margin-top:9px;color:var(--text-secondary);font-size:12px">Choose a GGUF model to begin.</div>';
    host.insertBefore(card,host.firstChild);
    document.getElementById('llmt-browse-model').onclick=()=>post({type:'browse',field:'model'});
    document.getElementById('llmt-browse-mmproj').onclick=()=>post({type:'browse',field:'mmproj'});
    document.getElementById('llmt-load').onclick=()=>post({type:'start',model:document.getElementById('llmt-model').value,mmproj:document.getElementById('llmt-mmproj').value,context:document.getElementById('llmt-context').value});
    document.getElementById('llmt-stop').onclick=()=>post({type:'stop'});
    post({type:'host-ready'});
  }
  if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',install,{once:true});else install();
})();)JS";

void HandleWebMessage(ICoreWebView2WebMessageReceivedEventArgs* args) {
    LPWSTR source = nullptr;
    if (FAILED(args->get_Source(&source)) || !source) return;
    const std::wstring sourceUrl(source); CoTaskMemFree(source);
    if (sourceUrl.rfind(LOCAL_UI_URL, 0) != 0 &&
        !(g_bootstrapUiVisible && sourceUrl.rfind(BOOTSTRAP_UI_URL, 0) == 0)) return;
    LPWSTR raw = nullptr;
    if (FAILED(args->TryGetWebMessageAsString(&raw)) || !raw) return;
    const std::wstring message(raw); CoTaskMemFree(raw);
    const std::wstring type = JsonStringField(message, L"type");
    if (type == L"host-ready") { PushHostStatus(); return; }
    if (type == L"open-webui") {
        if (!g_webReady) {
            SetStatus(L"WebUI is not ready yet. Wait for the local services to start.");
            return;
        }
        const auto result = ShellExecuteW(g_window, L"open", LOCAL_UI_URL, nullptr, nullptr, SW_SHOWNORMAL);
        if (reinterpret_cast<INT_PTR>(result) <= 32) SetStatus(L"Could not open WebUI in the default browser.");
        return;
    }
    if (type == L"open-workspace") {
        const auto workspace = fs::path(g_root) / L"workspace";
        std::error_code ec;
        fs::create_directories(workspace / L"python", ec);
        if (!ec) fs::create_directories(workspace / L"output", ec);
        if (ec) {
            SetStatus(L"Could not create the workspace folders.");
            return;
        }
        const auto result = ShellExecuteW(g_window, L"open", workspace.c_str(), nullptr, g_root.c_str(), SW_SHOWNORMAL);
        if (reinterpret_cast<INT_PTR>(result) <= 32) SetStatus(L"Could not open the workspace folder.");
        return;
    }
    if (type == L"browse") {
        const std::wstring field = JsonStringField(message, L"field");
        if (field == L"model") BrowseForModel(false);
        else if (field == L"mmproj") BrowseForModel(true);
        return;
    }
    if (type == L"start") {
        StartHost(JsonStringField(message, L"model"), JsonStringField(message, L"mmproj"), JsonStringField(message, L"context"));
        return;
    }
    if (type == L"stop") {
        Cleanup(); SetStatus(L"Stopped. Engine and Web UI services were terminated.");
        NavigateToBootstrapUi();
    }
}
void InitializeWebView() {
    fs::path userData = fs::path(g_root) / L"data" / L"WebView2";
    std::error_code ec; fs::create_directories(userData, ec);
    if (ec) { MessageBoxW(g_window, L"Could not create the package-local WebView2 data folder.", L"WebView2 startup error", MB_OK | MB_ICONERROR); return; }
    HRESULT hr = CreateCoreWebView2EnvironmentWithOptions(nullptr, userData.c_str(), nullptr,
        Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>([](HRESULT result, ICoreWebView2Environment* environment) -> HRESULT {
            if (FAILED(result) || !environment) {
                MessageBoxW(g_window, L"WebView2 initialization failed. Install or repair the Microsoft Edge WebView2 Runtime.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                return S_OK;
            }
            g_environment = environment;
            HRESULT controllerHr = g_environment->CreateCoreWebView2Controller(g_window,
                Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>([](HRESULT createResult, ICoreWebView2Controller* controller) -> HRESULT {
                    if (FAILED(createResult) || !controller) {
                        MessageBoxW(g_window, L"WebView2 could not create an embedded browser controller.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                        return S_OK;
                    }
                    g_controller = controller;
                    if (FAILED(g_controller->get_CoreWebView2(&g_webview))) {
                        MessageBoxW(g_window, L"WebView2 did not provide a browser view.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                        return S_OK;
                    }
                    g_controllerReady = true;
                    LayoutWebView();
                    HRESULT messageHr = g_webview->add_WebMessageReceived(Callback<ICoreWebView2WebMessageReceivedEventHandler>([](ICoreWebView2*, ICoreWebView2WebMessageReceivedEventArgs* args) -> HRESULT {
                        HandleWebMessage(args); return S_OK;
                    }).Get(), &g_messageToken);
                    g_messageHandlerRegistered = SUCCEEDED(messageHr);
                    HRESULT navigationHr = g_webview->add_NavigationCompleted(Callback<ICoreWebView2NavigationCompletedEventHandler>([](ICoreWebView2*, ICoreWebView2NavigationCompletedEventArgs* args) -> HRESULT {
                        BOOL success = FALSE;
                        if (g_uiVisible && SUCCEEDED(args->get_IsSuccess(&success)) && !success && g_running) {
                            ShowPlaceholder(L"The local WebUI could not be loaded. Check the web service log and try again.");
                            SetStatus(L"The local WebUI failed to load. Check logs\\web-*.log.");
                        } else if (g_uiVisible) PushHostStatus();
                        return S_OK;
                    }).Get(), &g_navigationToken);
                    g_navigationHandlerRegistered = SUCCEEDED(navigationHr);
                    if (!g_messageHandlerRegistered || !g_navigationHandlerRegistered) {
                        MessageBoxW(g_window, L"Could not register WebView2 event handlers.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                    }
                    HRESULT scriptHr = g_webview->AddScriptToExecuteOnDocumentCreated(kBridgeScript,
                        Callback<ICoreWebView2AddScriptToExecuteOnDocumentCreatedCompletedHandler>([](HRESULT addResult, LPCWSTR) -> HRESULT {
                            if (FAILED(addResult)) {
                                MessageBoxW(g_window, L"Could not install the native model-control bridge in the WebUI.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                                return S_OK;
                            }
                            g_scriptReady = true;
                            if (!StartDefaultModel()) NavigateToBootstrapUi();
                            return S_OK;
                        }).Get());
                    if (FAILED(scriptHr)) MessageBoxW(g_window, L"Could not register the WebUI bridge script.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
                    ShowPlaceholder(L"Starting the configured Qwen model. The main interface will open when it is ready.");
                    return S_OK;
                }).Get());
            if (FAILED(controllerHr)) MessageBoxW(g_window, L"WebView2 controller creation could not be started.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
            return S_OK;
        }).Get());
    if (FAILED(hr)) MessageBoxW(g_window, L"WebView2 environment creation could not be started. Verify the Microsoft Edge WebView2 Runtime is installed.", L"WebView2 startup error", MB_OK | MB_ICONERROR);
}
void ShutdownWebView() {
    if (g_webview && g_messageHandlerRegistered) g_webview->remove_WebMessageReceived(g_messageToken);
    if (g_webview && g_navigationHandlerRegistered) g_webview->remove_NavigationCompleted(g_navigationToken);
    g_messageHandlerRegistered = g_navigationHandlerRegistered = false;
    g_webview.Reset();
    if (g_controller) { g_controller->Close(); g_controller.Reset(); }
    g_environment.Reset();
    g_controllerReady = g_scriptReady = g_uiVisible = g_bootstrapUiVisible = g_localUiNavigationRequested = false;
}

void GetStartupWindowBounds(int& x, int& y, int& width, int& height) {
    RECT workArea{};
    if (!SystemParametersInfoW(SPI_GETWORKAREA, 0, &workArea, 0) ||
        workArea.right <= workArea.left || workArea.bottom <= workArea.top) {
        workArea = {0, 0, GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN)};
    }

    HWND taskbar = FindWindowW(L"Shell_TrayWnd", nullptr);
    RECT taskbarRect{};
    if (taskbar && GetWindowRect(taskbar, &taskbarRect)) {
        const int taskbarWidth = taskbarRect.right - taskbarRect.left;
        const int taskbarHeight = taskbarRect.bottom - taskbarRect.top;
        if (taskbarWidth >= taskbarHeight) {
            if (taskbarRect.top <= workArea.top && taskbarRect.bottom < workArea.bottom)
                workArea.top = taskbarRect.bottom;
            else if (taskbarRect.bottom >= workArea.bottom && taskbarRect.top > workArea.top)
                workArea.bottom = taskbarRect.top;
        } else {
            if (taskbarRect.left <= workArea.left && taskbarRect.right < workArea.right)
                workArea.left = taskbarRect.right;
            else if (taskbarRect.right >= workArea.right && taskbarRect.left > workArea.left)
                workArea.right = taskbarRect.left;
        }
    }

    const int availableWidth = workArea.right - workArea.left;
    const int availableHeight = workArea.bottom - workArea.top;
    width = availableWidth < 1280 ? availableWidth : 1280;
    height = availableHeight < 720 ? availableHeight : 720;
    if (width < 800) width = availableWidth;
    if (height < 560) height = availableHeight;
    x = workArea.left + (availableWidth - width) / 2;
    y = workArea.top + (availableHeight - height) / 2;
}

LRESULT CALLBACK WindowProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_CREATE) {
        g_window = hwnd;
        InitializeWebView();
        return 0;
    }
    if (msg == WM_SIZE) { LayoutWebView(); return 0; }
    if (msg == WM_GETMINMAXINFO) {
        auto* info = reinterpret_cast<MINMAXINFO*>(lp);
        info->ptMinTrackSize.x = 800; info->ptMinTrackSize.y = 560;
        return 0;
    }
    if (msg == WM_TIMER && wp == TIMER_POLL) { Poll(); return 0; }
    if (msg == WM_CLOSE) { Cleanup(); DestroyWindow(hwnd); return 0; }
    if (msg == WM_DESTROY) { ShutdownWebView(); PostQuitMessage(0); return 0; }
    return DefWindowProcW(hwnd, msg, wp, lp);
}
}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int show) {
    HRESULT com = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    if (FAILED(com)) {
        MessageBoxW(nullptr, L"Could not initialize the WebView2 COM apartment.", L"Startup error", MB_OK | MB_ICONERROR);
        return 1;
    }
    g_comInitialized = true;
    LPWSTR runtimeVersion = nullptr;
    HRESULT runtimeHr = GetAvailableCoreWebView2BrowserVersionString(nullptr, &runtimeVersion);
    if (runtimeVersion) CoTaskMemFree(runtimeVersion);
    if (FAILED(runtimeHr)) {
        MessageBoxW(nullptr, L"Microsoft Edge WebView2 Runtime is unavailable. Install the Evergreen WebView2 Runtime, then restart LocalLLMTest.", L"WebView2 Runtime required", MB_OK | MB_ICONERROR);
        CoUninitialize(); return 1;
    }
    WSADATA wsa{}; if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) { CoUninitialize(); return 1; }
    g_root = ExeDirectory();
    WNDCLASSEXW wc{}; wc.cbSize = sizeof(wc); wc.lpfnWndProc = WindowProc; wc.hInstance = instance;
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hIcon = static_cast<HICON>(LoadImageW(instance, MAKEINTRESOURCEW(IDI_APP_ICON), IMAGE_ICON,
        GetSystemMetrics(SM_CXICON), GetSystemMetrics(SM_CYICON), LR_SHARED));
    if (!wc.hIcon) wc.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
    wc.hIconSm = static_cast<HICON>(LoadImageW(instance, MAKEINTRESOURCEW(IDI_APP_ICON), IMAGE_ICON,
        GetSystemMetrics(SM_CXSMICON), GetSystemMetrics(SM_CYSMICON), LR_SHARED));
    if (!wc.hIconSm) wc.hIconSm = wc.hIcon;
    wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1); wc.lpszClassName = L"LocalLLMTestWindowsHost";
    if (!RegisterClassExW(&wc)) { WSACleanup(); CoUninitialize(); return 1; }
    int windowX = 0, windowY = 0, windowWidth = 1280, windowHeight = 720;
    GetStartupWindowBounds(windowX, windowY, windowWidth, windowHeight);
    HWND hwnd = CreateWindowExW(0, wc.lpszClassName, L"LocalLLMTest — Windows ARM64 HTP",
        WS_OVERLAPPEDWINDOW, windowX, windowY, windowWidth, windowHeight, nullptr, nullptr, instance, nullptr);
    if (!hwnd) { WSACleanup(); CoUninitialize(); return 1; }
    ShowWindow(hwnd, show); UpdateWindow(hwnd);
    MSG msg{}; while (GetMessageW(&msg, nullptr, 0, 0) > 0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    WSACleanup();
    if (g_comInitialized) CoUninitialize();
    return static_cast<int>(msg.wParam);
}
