# Security Policy / 安全策略

## Supported Versions / 支持版本

| Version | Supported |
| --- | --- |
| `1.50.x` (latest release) | ✅ |
| Older versions | ❌ |

## Reporting a Vulnerability / 报告安全漏洞

Please **do not** report security vulnerabilities through public GitHub issues, discussions, or pull requests.

如发现安全漏洞，请**不要**通过公开 Issue、Discussion 或 Pull Request 披露。

Instead, report them privately via **GitHub Private Vulnerability Reporting**:

请通过 **GitHub Private Vulnerability Reporting（私密漏洞报告）** 提交：

- <https://github.com/letoy-dev/letoy/security/advisories/new>

Please include as much of the following information as possible to help us reproduce and triage the issue quickly:

- Affected component (`app/`, `workerd/`, `runtime/`, or `tools/attach/`) and version (`letoy` version, Android version, device model)
- Clear reproduction steps or proof of concept
- Potential security impact (e.g., credential exposure, privilege escalation, unauthorized IPC/socket access)
- Suggested mitigation or fix (if any)

We aim to acknowledge new reports within **5 business days** and coordinate disclosure once a fix is ready.

## Scope & Security Boundaries / 安全边界说明

Issues in the following areas are especially high priority:

- **Local IPC isolation**: `workerd.sock` / `pty.sock` permissions, `@<package>.phone` abstract socket UID checks (`PhoneSocket`), or unauthorized cross-app access
- **Exported components**: `RemoteProvider` (`android.permission.DUMP` enforcement), `FileReceiverActivity`, `AskLetoy` share intents
- **Accessibility & Phone Control**: unintended screen/password leakage, bypass of risky-action confirmations, or unauthorized gesture injection
- **Runtime & Worker Pack supply chain**: SHA-256 / SHA-512 checksum bypass, npm registry allowlist bypass, path traversal during extraction, or `sshd` binding outside `127.0.0.1:8023`
- **Credential & diagnostics redaction**: leakage of API keys, OAuth tokens, or private keys in logs, diagnostics exports, or backups

### Out of Scope / 非本仓库范围

- Vulnerabilities inside third-party AI agent CLIs themselves (`claude`, `codex`, `dsh`, `agy`) or upstream AI provider APIs — please report those directly to their respective vendors.
- Attacks requiring physical root access or pre-existing `adb shell` access on an unlocked device (ADB already holds higher privileges than any normal Android app).
