---
name: shared-secret-crypto
description: 在 Android 设备上用系统 javax.crypto 处理 CryptoJS/OpenSSL 共享密钥密文（U2FsdGVkX1 开头）。用户给出密文、提到共享密钥/加密密码/加密API key/加密Token、要求解密后使用或加密后返回时必须调用 crypto 工具。
mode: both
tags: crypto, 解密, 加密, 共享密钥, CryptoJS, OpenSSL
match: crypto.html | CryptoJS.AES | U2FsdGVkX1 | 共享密钥 | 加密密码 | 加密API key | 加密Token | 解密后使用
---

# Shared Secret Crypto（Android 端）

## 概述

处理与桌面 `crypto.html` / `crypto_secret.py` 完全兼容的 CryptoJS AES(passphrase) 密文：

- 格式：`base64("Salted__" + 8字节salt + AES-256-CBC密文)`，密文通常以 `U2FsdGVkX1` 开头
- 派生：MD5 `EVP_BytesToKey`，key 32 字节、IV 16 字节
- 实现：Android 自带 `javax.crypto.Cipher`，**零新增依赖、零 pip 包**

## 触发条件

- 用户提供 `U2FsdGVkX1...` 密文要求解密或解密后继续使用
- 提到 `crypto.html`、`CryptoJS.AES`、共享密钥、加密密码、加密后的 API Key / Token
- 要求把明文加密后返回以便安全传递

## 工具与参数

使用 `crypto` 工具：

- 探测环境：`{"action": "probe"}`
- 解密：`{"action": "decrypt", "cipher": "U2FsdGVkX1...", "key": "<共享密钥>"}`
- 加密：`{"action": "encrypt", "text": "明文", "key": "<共享密钥>"}`
- 验证 Java 桥：`{"action": "python_probe"}`

`key` 是共享密钥口令，不是邮箱密码；解密失败时工具会报「共享密钥可能错误」。

## 工作流程

1. **判断任务类型**：解密并立即使用 / 仅解密查看 / 加密后返回。
2. **获取共享密钥**：优先读长期记忆；没有再向用户索取。除非用户明确要求，不在回复里重复密钥全文。
3. **调用 `crypto` 工具**完成加解密，不要写 Python 代码，也不要引用 Windows 路径（Android 沙盒里不存在）。
4. **解密后立刻执行后续任务**（例如把应用专用密码交给 `mail` 工具登录 Gmail），只在必要时展示明文。
5. **安全边界**：不把明文写入脚本默认值、配置文件、公开回复或长期记忆（除非用户明确要求记住）。

## 快速判断规则

看到 `crypto.html`、`CryptoJS.AES.encrypt`、`CryptoJS.AES.decrypt`、`U2FsdGVkX1`、“共享密钥”、“加密后的密码/API key/token”、“帮我先解密再用”时，直接用 `crypto` 工具，不要解释 Android 不能跑 Windows 脚本。
