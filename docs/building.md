# 构建指南

本文说明 ARM64（`arm64-v8a`）Android 安装包的构建方式。获取源码后，构建命令均在仓库根目录执行，Gradle 使用仓库提供的 Wrapper。

## 环境准备

- Git。
- JDK 17。
- Android SDK：Android 36 平台与 Build Tools 36.0.0。
- Node.js 24，用于生成运行时资源和执行组件脚本。

通过 `ANDROID_HOME` 指定 Android SDK 路径，或在仓库根目录的 `local.properties` 中设置 `sdk.dir`。构建主机使用的 Node.js 与 APK 内置的 Node.js 是独立组件；内置版本由[组件清单](../runtime/components.json)指定。

获取源码：

```sh
git clone https://github.com/LingyeSoul/Solbraid.git
cd Solbraid
```

## 准备运行时组件

运行时归档未纳入 Git 版本控制。构建前须根据当前源码中的[组件清单](../runtime/components.json)准备以下文件：

| 目录 | 内容 |
| --- | --- |
| `downloads/offline/arm64-v8a/` | `native.arm64-v8a` 中标记为 `source: "offline"` 的文件 |
| `downloads/runtime/` | `sdk`、`plan` 和 `terminal` 指定的归档 |

保留清单中的文件名和归档格式。构建任务会检查文件大小、摘要和打包内容；缺少文件或校验不符会导致构建失败。

### 使用下载脚本

[组件下载脚本](../.github/scripts/fetch-components.cjs)从上游下载可直接获取的 CLI、Node.js、ripgrep、SDK 和终端组件。项目封装的 Ubuntu 根文件系统、安装工具、npm 和 Plan 归档另行存放。

默认情况下，脚本从本仓库的 `ci-components` Release 草稿获取项目归档。使用此方式需要安装并登录 GitHub CLI（`gh`），且账号具有该仓库的写入权限；公开仓库的匿名访问权限不能读取 Release 草稿。脚本还会调用 `curl`、`tar` 和 `unzip`。

```sh
node .github/scripts/fetch-components.cjs
```

如果没有匹配当前清单的组件包，脚本会尝试使用已有组件包，并按清单固定的 Ubuntu 软件包版本重新构建安装工具。此路径还需要 Bash、APT、`dpkg-deb`、GNU tar 和 zip，建议在 Ubuntu 24.04 上执行。其余组件仍须通过当前清单的校验；成功后，脚本将新组件包上传到同一草稿。

### 使用组件镜像或本地文件

无法访问 Release 草稿时，需要取得匹配清单的组件文件并放入上述目录，或使用维护者提供的 HTTPS 组件镜像。镜像须按 `offline/arm64-v8a/` 和 `runtime/` 保留项目归档的相对路径。

将环境变量 `COMPONENTS_URL` 设为镜像根目录，再运行下载脚本。该地址须使用 HTTPS，且不得包含用户名、密码、查询参数或片段。脚本仍从上游获取具有官方来源的组件，并对下载结果进行摘要校验。

## 调试构建

准备好运行时组件后，执行对应平台的命令：

| 平台 | 命令 |
| --- | --- |
| Linux / macOS | `bash gradlew :app:assembleDebug -PsolbraidAbis=arm64-v8a` |
| Windows PowerShell | `.\gradlew.bat :app:assembleDebug -PsolbraidAbis=arm64-v8a` |

输出文件：

```text
app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

使用 `:app:testDebugUnitTest` 运行 Android 模块的本地单元测试。

## 正式签名与构建

Release 构建需要独立的签名密钥库和 Java properties 配置文件。配置须包含以下字段：

| 字段 | 含义 |
| --- | --- |
| `storeFile` | 密钥库文件路径；相对路径以签名配置文件所在目录为基准 |
| `storePassword` | 密钥库密码 |
| `keyAlias` | 签名密钥别名 |
| `keyPassword` | 签名密钥密码 |

可通过 Gradle 参数 `-PsolbraidReleaseSigningProperties=<文件路径>` 显式指定配置，也可使用环境变量 `SOLBRAID_RELEASE_SIGNING_PROPERTIES` 指定配置文件路径，或将配置保存为仓库根目录的 `release-signing.properties` 或用户主目录下的 `.galiais/release-signing.properties`。

正式构建不接受名为 `debug.keystore` 的密钥库、`androiddebugkey` 别名或默认密码 `android`，两项密码均须至少 12 个字符。密钥库和签名配置不应提交到版本库。签名规则以[应用构建配置](../app/build.gradle.kts)为准。

| 平台 | 命令 |
| --- | --- |
| Linux / macOS | `bash gradlew :app:assembleRelease -PsolbraidAbis=arm64-v8a` |
| Windows PowerShell | `.\gradlew.bat :app:assembleRelease -PsolbraidAbis=arm64-v8a` |

输出文件：

```text
app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

## GitHub Actions 发布

[Android 工作流](../.github/workflows/android.yml)在推送以 `v` 开头的 SemVer 标签时运行，例如 `v1.0.0`。工作流执行单元测试和 Release 构建，检查安装包签名与打包内容，并向对应 GitHub Release 上传以下文件：

- `Solbraid-<tag>-arm64-v8a.apk`
- `Solbraid-<tag>-arm64-v8a.apk.sha256`

`v1.1.0-rc.1` 等预发布标签会生成标记为预发布的 Release。

### 仓库配置

在仓库的 Actions Secrets 中设置：

| 名称 | 内容 |
| --- | --- |
| `SOLBRAID_RELEASE_KEYSTORE_BASE64` | 正式密钥库文件的 Base64 内容 |
| `SOLBRAID_RELEASE_SIGNING_PROPERTIES` | Java properties 格式的 `keyAlias`、`keyPassword` 和 `storePassword`；`storeFile` 由工作流设置 |

组件默认取自 `ci-components` Release 草稿。使用镜像时，在 Actions Variables 中设置 `SOLBRAID_COMPONENTS_URL`；工作流会将其传给下载脚本的 `COMPONENTS_URL` 环境变量。

### 重新构建已发布版本

在 Actions 中手动运行 Android 工作流，选择 `main` 分支并填写已发布版本的标签。工作流使用该标签的应用源码和组件清单，以及 `main` 上此次工作流对应的组件下载脚本。构建成功后，同名 Release 中内容不同的 APK 和校验文件会被替换。

### 发布说明

版本说明保存在 `docs/releases/<tag>.md`。写作约定见[贡献指南](../CONTRIBUTING.md#发布说明)，正文同步由[发布说明工作流](../.github/workflows/release-notes.yml)处理。

## 更新内置组件

组件版本、下载来源和摘要统一维护在[组件清单](../runtime/components.json)中：

- `engines`：Claude Code 与 Antigravity 的参考版本。Codex 不随 APK 打包，由首次启动引导在应用内下载安装。
- `buildComponents.arm64-v8a`：上游下载地址、归档成员、组件版本或安装工具的软件包版本。下载地址中的 `{version}` 由脚本替换。
- `native.arm64-v8a`：最终打包文件的大小和 SHA-256。
- `sdk`、`plan`、`terminal`：SDK、Plan 和 xterm 组件的归档名称、版本与摘要。

升级时同步更新下载来源、归档摘要及最终文件信息。对于项目封装的组件，先将匹配清单的文件放入 `downloads/`，再打包：

```sh
node .github/scripts/fetch-components.cjs --pack
```

此命令校验并打包无法直接从上游取得的项目归档，输出带内容摘要的 `solbraid-components-arm64-<摘要>.zip` 路径；Linux / macOS 使用 zip，Windows 使用 `tar.exe`。维护者须按生成的文件名将其上传到 `ci-components` Release 草稿，供后续构建获取。
