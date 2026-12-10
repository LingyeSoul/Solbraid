# 参与贡献

## 报告问题

在 [Issues](https://github.com/LingyeSoul/Solbraid/issues) 搜索已有记录。报告故障时，提供应用版本、Android 版本、运行模式和复现步骤。涉及 Agent 时，附上名称和版本。日志只需保留第一条相关错误，并移除令牌、密钥和私人会话内容。

功能建议请说明使用场景、当前遇到的限制和期望结果。涉及账号、权限或数据泄露的问题，请使用[私密安全报告](https://github.com/LingyeSoul/Solbraid/security/advisories/new)。

设备适配、Agent 集成或其他跨模块合作，可先在 Issue 中说明目标、涉及的模块和验收方式，便于维护者协调分工。

## 提交代码

从 `main` 创建工作分支，每个 Pull Request 聚焦一项变更。说明用户可见的变化、影响范围和已完成的验证。涉及设备兼容性时，注明设备架构、Android 版本及 Root 或 PRoot 模式。

提交标题与正文统一使用英文，标题遵循 Conventional Commits，例如 `fix(chat): preserve drafts when resuming conversations`。构建步骤见 [README](README.md#构建)。签名文件、私钥和本机离线组件保存在仓库外或已忽略的目录中。

## 发布说明

发布说明使用英文，按需采用 `Added`、`Changed`、`Deprecated`、`Removed`、`Fixed` 和 `Security` 分类，只列出对应版本中值得用户关注的变化。每项说明应准确描述功能变化或已修复的问题，统一产品名称和术语，避免笼统承诺、宣传措辞和重复内容。

发布说明不包含测试数量、验证范围、审查过程、操作记录或开发者工作总结。安装要求、升级注意事项和下载信息仅在与使用该版本有关时列出。源文件保存在 `docs/releases/<tag>.md`，与 GitHub Release 正文同步维护。

参考 [GitHub 发布说明文档](https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes)和 [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)。分类方式是本项目采用的约定，并非 GitHub 强制格式。
