---
name: mail-163
description: 在 Android 设备上通过内嵌 Python 收发 163 邮箱邮件（SMTP/IMAP）。用户提及 163 邮件、收件箱、搜索邮件、发邮件、下载附件、授权码时使用。调用 mail 工具，provider=163。
mode: both
tags: 163, 网易邮箱, 邮件, 发邮件, 收邮件, 邮箱, email, mail163
match: 163|网易|授权码|发邮件|收邮件|收件箱|搜索邮件|下载附件
---

# 163 邮箱邮件工具（Android 端）

## 触发条件
用户要求通过 163 邮箱发送、查看、搜索邮件或下载附件，或提到 163 / 网易邮箱 / 授权码。

## 工具与参数
使用 `mail` 工具，`provider=163`，`argv` 是命令行参数数组（与桌面 mail163_tool.py 一致）：

- 列表：`argv: ["list", "-n", "10"]`，可加 `"-o", "文件路径"` 输出 JSON
- 读取：`argv: ["read", "邮件ID"]`
- 搜索（支持中文）：`argv: ["search", "关键词", "-n", "20"]`
- 下载附件：`argv: ["download", "邮件ID", "附件名"]`，可加 `"-o", "目录"`
- 发送：`argv: ["send", "--to", "收件人", "--subject", "主题", "--body", "正文"]`，可加 `"--cc"`, `"--attachment"`

首次使用或换账号时传 `email` 和 `password`（163 客户端授权码，不是登录密码）；凭据写入 App 私有 `.workbuddy/mail163.conf`，之后可省略。

## 关键特性
- IMAP ID 命令自动发送，避免 163 的 "Unsafe Login" 错误
- 中文搜索在客户端本地过滤（IMAP 协议本身只支持 ASCII）
- 附件名支持部分匹配

## 验证
工具返回 `exit=0` 且输出含 `[OK]` 或邮件列表即为成功；`exit!=0` 时把 stderr 原样告知用户，不要臆测。

## 回答格式
简述操作结果（收件人/主题或找到几封邮件），附上工具返回的关键信息；不要把授权码回显给用户。

---

以下是原桌面版 SKILL.md 的命令参考（仅供参数语义参考，Android 端一律通过 `mail` 工具调用，不要试图在沙盒里找这些路径）：

# 163 邮箱邮件工具 v2.3

通过 163 邮箱的 IMAP/SMTP 协议，在命令行中收邮件、读正文、搜索邮件、发送邮件、下载附件。

## 重要特性

- ✅ 支持中文搜索（IMAP搜索只支持ASCII，本工具在本地过滤支持中文）
- ✅ 结果输出到JSON文件，避免终端乱码
- ✅ 参数化登录，无需配置文件即可使用
- ✅ IMAP ID命令自动发送，避免"Unsafe Login"错误
- ✅ 支持发送邮件（含附件、CC）

## 认证方式

### 方式1：命令行参数（推荐）

```bash
python mail163_tool.py --email xxx@163.com --auth-code xxxxx <command>
```

### 方式2：配置文件（手动创建 `~/.workbuddy/mail163.conf`）

脚本会读取 `~/.workbuddy/mail163.conf`（JSON 格式），若命令行未提供 `--email`/`--auth-code` 则自动读取：

```json
{
  "email": "xxx@163.com",
  "auth_code": "xxxxx"
}
```

> 注意：本工具**没有** `config set` 子命令（仅支持 list/read/search/download/send）。配置文件的 `auth_code` 是 163 邮箱客户端授权码，务必保证文件权限仅自己可读（Windows 下勿提交到版本库）。

## 命令用法

### 1. 列出邮件列表

```bash
# 列出最新10封邮件到JSON文件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx list -n 10 -o /tmp/mails.json

# 直接显示（可能有乱码）
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx list
```

### 2. 读取邮件内容

```bash
# 读取邮件并保存到JSON
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx read 35 -o /tmp/mail35.json
```

### 3. 搜索邮件（支持中文）

```bash
# 搜索包含"龙族"的邮件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx search 龙族 -o /tmp/shimen.json

# 搜索发件人
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx search idea2real -o /tmp/search.json
```

### 4. 下载附件

```bash
# 下载邮件35的附件（支持部分匹配）
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx download 35 hk-ipo

# 下载到指定目录
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx download 35 hk-ipo -o ~/Desktop
```

### 5. 发送邮件

```bash
# 发送简单邮件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx send \
  --to recipient@163.com \
  --subject "邮件主题" \
  --body "邮件正文内容"

# 发送带附件的邮件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx send \
  --to recipient@163.com \
  --subject "带附件的邮件" \
  --body "请查看附件" \
  --attachment /path/to/file.zip

# 发送带多个附件的邮件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx send \
  --to recipient@163.com \
  --subject "多附件邮件" \
  --body "请查看附件" \
  --attachment file1.pdf file2.xlsx

# 发送带CC的邮件
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx send \
  --to recipient@163.com \
  --cc "cc1@163.com,cc2@gmail.com" \
  --subject "带抄送的邮件" \
  --body "正文内容"

# 正文从文件读取（以@开头）
python3 mail163_tool.py --email xxx@163.com --auth-code xxxxx send \
  --to recipient@163.com \
  --subject "长邮件" \
  --body "@/tmp/long_body.txt"
```

## 快速使用示例

```bash
# 查看收件箱（请替换为自己的邮箱与授权码）
python3 mail163_tool.py --email YOUR_163_EMAIL --auth-code YOUR_AUTH_CODE list -n 20 -o /tmp/inbox.json

# 读取指定邮件
python3 mail163_tool.py --email YOUR_163_EMAIL --auth-code YOUR_AUTH_CODE read 32 -o /tmp/mail32.json

# 搜索含"龙"的邮件
python3 mail163_tool.py --email YOUR_163_EMAIL --auth-code YOUR_AUTH_CODE search 龙 -o /tmp/dragon.json

# 下载邮件35的附件（附件名部分匹配）
python3 mail163_tool.py --email YOUR_163_EMAIL --auth-code YOUR_AUTH_CODE download 35 hk-ipo

# 发送邮件
python3 mail163_tool.py --email YOUR_163_EMAIL --auth-code YOUR_AUTH_CODE send \
  --to recipient@163.com \
  --subject "测试邮件" \
  --body "正文内容"
```

> ⚠️ **安全提醒**：授权码属于敏感凭据，请勿硬编码到命令或文档中。建议通过环境变量 `MAIL163_EMAIL` / `MAIL163_AUTH_CODE` 或配置文件 `~/.workbuddy/mail163.conf` 提供，避免泄露。

## 输出JSON格式

### list 命令输出

```json
{
  "total": 36,
  "count": 5,
  "emails": [
    {
      "id": "36",
      "date": "2026-05-02 13:55",
      "from": "ideareal@163.com",
      "subject": "检查Skill：收发163邮件"
    }
  ]
}
```

### read 命令输出

```json
{
  "id": "32",
  "from": "idea2realsoft@gmail.com",
  "to": "ideareal@163.com",
  "date": "2026-04-30 17:49",
  "subject": "【师门纪律】收到任务先回应...",
  "body": "师父、各位师兄弟：\n\n大家好...",
  "attachments": []
}
```

## 注意事项

1. **授权码**：163邮箱使用"客户端授权码"，不是登录密码
2. **安全**：建议通过参数传递凭据，用完不留痕
3. **中文搜索**：IMAP协议本身不支持中文搜索，本工具通过获取全部邮件后在本地过滤实现
4. **附件下载**：支持附件名部分匹配，如 `hk-ipo` 可匹配 `hk-ipo-reminder.tar.gz`

## 故障排除

### "Unsafe Login" 错误

确保使用了IMAP ID命令。本工具已自动处理。

### 中文乱码

使用 `-o` 参数输出到JSON文件，然后用Python读取：
```bash
python3 -c "import json; print(json.load(open('/tmp/mails.json'), ensure_ascii=False))"
```

## 文件路径

- 脚本：`~/.workbuddy/skills/mail-163/scripts/mail163_tool.py`
- 配置文件：`~/.workbuddy/mail163.conf`
