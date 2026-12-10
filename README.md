<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="108" height="108" alt="Solbraid Logo" />

# Solbraid

[![Android](https://img.shields.io/badge/Android-9.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](app/build.gradle.kts)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](app/src/main/java/com/galiais/agent)
[![Linux](https://img.shields.io/badge/Linux-Ubuntu%2024.04%20(Root%20%2F%20PRoot)-E95420?style=flat-square&logo=ubuntu&logoColor=white)](runtime/components.json)
[![License](https://img.shields.io/badge/License-AGPL--3.0-blue?style=flat-square)](LICENSE)

</div>

Solbraid 是面向 Android 的 AI 编程客户端，集成 Codex、Claude Code、Antigravity CLI、OpenCode 2、Pi 与 OMP，并提供基于 Ubuntu 24.04 的本地运行环境。用户可在应用中管理项目与会话、编辑文件、运行终端命令，也可通过 SSH 连接远程主机。

![Solbraid](docs/images/solbraid-overview.webp)

## 主要功能

- **Agent 与模型配置**：选择 Agent、服务商和模型，在 Agent 管理中调整全局或项目配置，支持可视化设置与配置文件编辑。
- **联网搜索代搜**：Claude 会话使用自定义服务商、且上游不支持联网时，由本机调用搜索 API（Tavily、Brave、Exa、Firecrawl、DeepSeek、火山豆包等），把网页结果交给模型并附带 URL。
- **项目与会话**：按工作区组织项目和会话，发送文本与图片，查看命令输出、文件差异和生成内容预览，支持编辑重发与会话分支。
- **本地开发环境**：使用 Ubuntu 终端和文件编辑器，通过环境中心配置环境变量、PATH 与 Git，通过工具链中心安装编译器、SDK 和项目依赖。
- **多 Agent 协作**：通过 Super-Agent 编排为不同角色分配 Agent 和模型，支持在独立的 Git 工作树中并行执行任务，并审查、合并或丢弃任务改动。
- **扩展与用量管理**：管理指令、MCP 服务、技能、子代理和插件，查看请求与会话的模型用量及估算费用。
- **远程开发**：管理 SSH 主机和密钥，使用远程终端、SFTP 文件传输与端口转发。
- **设备操控**：授权 Agent 操作手机，或连接已配对的 Windows、macOS、Linux 电脑。电脑端部署方式见 [PC Agent 使用说明](pc-agent/README.md)。

## 安装

从 [GitHub Releases](https://github.com/LingyeSoul/Solbraid/releases/latest) 下载并安装 APK。当前发布的安装包适用于 **Android 9.0 及以上版本的 ARM64 设备**（`arm64-v8a`）。Release 页面提供 APK 的 SHA-256 校验文件和版本变更说明。

运行环境支持以下两种模式：

| 模式 | 实现方式 | 使用条件 |
| --- | --- | --- |
| 免 Root 模式 | PRoot | 无需 Root 权限 |
| Root 模式 | chroot | 设备已取得 Root 权限，并向 Solbraid 授权 |

Ubuntu 环境与 Codex 随 APK 提供；Claude Code、Antigravity、OpenCode 2、Pi 与 OMP 在应用内下载安装。调用在线模型需要网络连接，以及所选服务支持的账号授权或 API 密钥。额外工具链和项目依赖按需下载。

## 开始使用

1. 启动应用，选择运行模式。应用会自动安装并启动相应的 Linux 环境；选择 Root 模式时，按提示完成授权。
2. 在「设置 → Agent 管理」中查看 Agent 状态并完成所需配置。使用 API 服务时，在「设置 → 服务商」中配置服务地址、认证信息和模型。
3. 创建项目，或新建会话并指定 Linux 工作目录，选择要使用的 Agent、服务商和模型。
4. 在会话中提交任务，查看执行结果与文件改动。需要其他开发工具时，在「工具链中心」安装对应组件。

两种运行模式的工作区和会话分别保存，可通过「设置 → 运行环境」切换。切换模式不会自动迁移另一模式的数据。使用 Super-Agent 的 Git 工作树隔离功能时，项目须为已有提交的 Git 仓库。

## 构建

应用使用 Kotlin 与 Jetpack Compose 开发，通过仓库内的 Gradle Wrapper 构建。构建环境需要 JDK 17、Android SDK 36 和 Node.js 24，并须提前准备与[组件清单](runtime/components.json)匹配的运行时文件。

组件获取、调试构建、正式签名及 GitHub Actions 发布流程见[构建指南](docs/building.md)。内置 Agent 和运行时组件的版本以组件清单为准。

## 参与贡献

欢迎通过 [Issues](https://github.com/LingyeSoul/Solbraid/issues) 报告问题或提出功能建议，也可以提交 Pull Request 改进代码和文档。提交前请阅读[贡献指南](CONTRIBUTING.md)，了解问题报告所需信息与提交约定。

安全漏洞请按[安全政策](SECURITY.md)通过私密渠道报告。

## 致谢

本项目已在 [LINUX DO 社区](https://linux.do) 发布，感谢社区的支持与反馈。

## 许可证

Solbraid 的项目代码采用 [GNU Affero General Public License v3.0（AGPL-3.0）](LICENSE)。所集成的第三方组件遵循各自的许可证。
