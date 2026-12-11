# Solbraid UI 参考生态全景调研与架构整理（9 站对标）

> 本文档整理了 9 个现代前端与 AI-Native UI 参考站点的一手架构、组件清单、动效与设计哲学，并将其映射到 Solbraid 的 **Jetpack Compose + 语义令牌（`G` / `D`）+ VSync 共享动效时钟 + 原生 SDUI** 体系中，作为内置组件库 `com.galiais.agent.ui.ds` 的设计依据。

---

## 一、9 大参考站全景速览矩阵

| # | 站点 | 核心定位 | 规模与形态 | 授权 / 接入方式 | Solbraid 核心吸收点 |
|---|---|---|---|---|---|
| 1 | **Base UI** (`base-ui.com`) | 无样式、无障碍 Headless 交互原语底座（Radix / Floating UI / MUI 核心作者打造） | 37 个无样式组件 + 4 个工具（`mergeProps` / `useRender` / `DirectionProvider` / `CSPProvider`） | MIT / `@base-ui/react` | **行为与样式彻底解耦**；Compound Parts 复合结构；显式状态契约；可中途平滑取消的过渡态（`starting-style` / `ending-style`）；无障碍与 RTL 一等公民 |
| 2 | **shadcn/ui** (`ui.shadcn.com`) | 代码自有型（Open Code）组件分布平台 + 语义令牌体系 + AI Elements | 64+ 基础组件 + 22 AI Elements + `Typeset` 排版系统 + Registry JSON Schema & MCP | MIT / CLI 源码落库 | **Open Code 代码自有**；成对语义色令牌（`surface` / `onSurface`、`primary` / `onPrimary`）；确定性 `Variant × Size × Tone` 变体矩阵；**机器可读 Registry 清单**；AI Elements 完整组件分类 |
| 3 | **Cilo** (`cilo.sh`) | 基于 shadcn 底座的「Core + Optional Parts」模块化补齐注册表 | 14 组自有核心组件 + 1,163 个 Agent 可检索块 | MIT / 无密钥 MCP + shadcn CLI | **Core（持有状态）+ Optional Parts（复用宿主外观，零私有样式污染）**；面向 AI Agent 的按功能检索注册表；补齐 `Working Arc` / `Thinking Orb` / `Beam` / `Meter` / `Stepper` / `Tree` |
| 4 | **beUI** (`beui.dev`) | 跨 React & React Native 的动效组件与微交互系统 | 243 React + 89 React Native 组件（94 动效基础 + 17 图表 + 28 微交互 + 49 音效 + 23 AI Agents + 39 Blocks） | 开源基础 + Pro / shadcn CLI + MCP + WebMCP | **动效四问决策框架**（频率 / 目的 / 物理曲线 / 减弱动效降级）；`<300ms` 交互时长矩阵；`Hold Action Button` / `Action Swap` / `Overflow Actions` / `Dynamic Island`；触觉与听觉语义映射 |
| 5 | **Rare UI** (`rareui.com`) | 高辨识度精品动效组件注册表（开源仓 `swamimalode07/rare-ui`） | AI Kit + Navigation + Inputs + Display + Feedback（注：官网直连存在 Vercel 安全验证，清单依据公开目录与开源仓库核实） | 开源 / shadcn CLI + MCP | **克制高工艺微交互**：`Inline AI Status`（阶段图标+计时+扫光）、`AI Prompt Box`、`Web Search` 引用卡、`Grid Reveal` 生图渐显、`Delete Button` 防误触、全局 `prefers-reduced-motion` |
| 6 | **Beautiful UI** (`beautifului.dev`) | AI-Native 人机协作精工 20 原语（Turbo Studio） | 20 个高完成度 AI 协作原语（01–20 编号陈列） | Copy-paste 原语 | **AI 协作核心 20 件套黄金参考**：`Loading State`、`Thinking`（Steps/Reasoning/Search/Coding）、`Streaming Text`（内联引用+追问）、`Approval Card`（多步审批）、`Tool Chips`、`Task Rows`（双态）、`Recommendation Card`（置信度仪表）、`Diff/Filter Table` |
| 7 | **affectUI** (`affectui.com`) | 零依赖单文件 AI 产品与多 Agent 编排超级组件库 | 296 项（180 组件 + 58 页面 + 16 区块 + 31 插画 + 11 动效；75 项 MIT 免费 + 221 项 Pro） | MIT + Pro / 单文件零依赖 + MCP | **多 Agent 编排可视化标杆**：`Agent Branches`（分叉汇合）、`Agent Checkpoints`（回退分叉）、`Agent Crew`、`Agent Handoff / Swimlanes / Trail / Flame Graph`、`Autonomy Dial`、`Token Budget`、`Context Compaction`、`Run Controls`；暗色与减弱动效内置 |
| 8 | **Libraries.dev** (`libraries.dev`) | AI 界面视觉特效微库 + 端侧感知模型（跨 React / SwiftUI / Android） | 9 个 MIT 特效微库 + 3 个端侧感知模型（Mood / Voice Position / Magnetic UI） | MIT（9 个特效库）+ Model License | **黄金节制投放法则（Placement Rules）**：`<2s` 零特效、`≥2s` 思考球、`>3s` 工作元素微流光边框、**严禁同一元素或相邻元素叠加两个特效** |
| 9 | **Inspora** (`inspora.design`) | 按小时更新的视觉/产品/动效设计灵感归档库（非代码库） | Web / Branding / Product / Motion / Illustration / 3D / Print 多图/视频归档与创作者溯源 | 视觉灵感评测池 | **前沿交互工艺风向标**：`Hold to Delete`、`Dense AI Agent Dashboard`、`Dynamic Island`、`Voice Orb`、`Linked Panels`、`Source Map`、`Deployment Deck Cards`、`UI Simplification`——用作持续视觉品味标尺 |

---

## 二、逐站深度拆解

### 1. Base UI (`base-ui.com`) — Headless 行为底座范式
- **定位**：由 Radix、Floating UI 与 Material UI 原班作者打造的“无样式、无障碍、面向长期演进”的基础行为组件库。
- **完整组件清单（37 组件 + 4 工具）**：
  - **展示与折叠**：`Accordion`、`Avatar`、`Collapsible`、`Meter`、`Preview Card`、`Progress`、`Scroll Area`、`Separator`、`Tabs`、`Toolbar`、`Tooltip`
  - **表单与输入**：`Autocomplete`、`Button`、`Checkbox`、`Checkbox Group`、`Combobox`、`Field`、`Fieldset`、`Form`、`Input`、`Number Field`、`OTP Field`、`Radio Group`、`Select`、`Slider`、`Switch`、`Toggle`、`Toggle Group`
  - **浮层与导航**：`Alert Dialog`、`Context Menu`、`Dialog`、`Drawer`（支持轻扫关闭）、`Menu`、`Menubar`、`Navigation Menu`、`Popover`、`Toast`
  - **核心工具**：`CSP Provider`、`Direction Provider`（RTL）、`mergeProps`、`useRender`
- **关键架构精髓**：
  1. **Compound Parts + `render` 组合**：通过 `<Menu.Root><Menu.Trigger render={<MyButton />} /><Menu.Popup /></Menu.Root>` 消除样式与行为的强绑定。
  2. **状态驱动样式钩子**：组件通过 `state` 回调与 `data-*` 属性（如 `[data-checked]`、`[data-open]`、`[data-disabled]`）暴露语义状态，而不把样式写死在组件内部。
  3. **可中途取消的过渡态**：显式区分 `starting-style` 与 `ending-style`，推荐使用可中断过渡而非不可逆关键帧动画，防止快速开关弹窗/面板时跳变。

### 2. shadcn/ui (`ui.shadcn.com`) — Open Code、语义令牌与 AI Elements
- **定位**：现代设计系统事实标准——“不是黑盒依赖包，而是通过 CLI / Registry 把可定制源码落到项目里的代码分发平台”。
- **组件与体系全景**：
  - **核心 UI（64+ 组件）**：`Accordion`、`Alert`、`Alert Dialog`、`Aspect Ratio`、`Attachment`、`Avatar`、`Badge`、`Breadcrumb`、`Bubble`、`Button`、`Button Group`、`Calendar`、`Card`、`Carousel`、`Chart`、`Checkbox`、`Code Block`、`Collapsible`、`Combobox`、`Command`、`Context Menu`、`Data Table`、`Date Picker`、`Dialog`、`Direction`、`Drawer`、`Dropdown Menu`、`Empty`、`Field`、`Hover Card`、`Input`、`Input Group`、`Input OTP`、`Item`、`Kbd`、`Label`、`Marker`、`Menubar`、`Message`、`Message Scroller`、`Native Select`、`Navigation Menu`、`Pagination`、`Popover`、`Progress`、`Questionnaire`、`Radio Group`、`Resizable`、`Scroll Area`、`Select`、`Separator`、`Sheet`、`Sidebar`、`Skeleton`、`Slider`、`Spinner`、`Switch`、`Table`、`Tabs`、`Textarea`、`Toast`、`Toggle`、`Toggle Group`、`Tooltip`、`Trace`、`Typography`
  - **AI Elements（22 项）**：`Chain of Thought`、`Chat`、`Checkpoint`、`Confirmation`、`Context`、`File Tree`、`Inline Citation`、`Message`、`Model Selector`、`Plan`、`Prompt Input`、`Queue`、`Reasoning`、`Sources`、`Stack Trace`、`Subagent`、`Suggestion`、`Task`、`Terminal`、`Test Results`、`Tool`
  - **Typeset**：面向渲染 Markdown / 流式对话文本的容器级排版单文件样式体系。
  - **Registry & MCP**：标准化 `registry.json` / `registry-item.json` JSON Schema、多命名空间（`@namespace/item`）、内置 MCP Server 供 AI 助手检索并按需安装。
- **核心设计规范**：成对 OKLCH 语义令牌（`background`/`foreground`、`card`/`card-foreground`、`primary`/`primary-foreground`、`muted`/`muted-foreground`、`destructive`、`border`、`ring`），配合显式变体枚举保证风格一致。

### 3. Cilo (`cilo.sh`) — Core + Optional Parts 补齐范式
- **定位**：专门补齐 shadcn 原生缺口的 MIT 开源组件与 1,163 块 Agent 可检索注册表（零账号、零 API Key，纯只读 MCP 检索）。
- **14 组核心自有组件**：
  - **AI 专属**：`Beam`（四角自适应流光边）、`Chat Composer`（自生长输入框）、`Thinking Orb`（点阵思考球，结束演化为 ✓/✗/! 且继承前景色）、`Voice Glow`（语音底部升光）、`Voice Words`（语音逐词填充字幕）、`Working Arc`（工作态细旋转弧）
  - **数据与交互补齐**：`Data Table`、`File Upload`、`Meter`（条形/环形量表 + 越界文案）、`Number Field`、`Rating`、`Sortable`、`Stepper`、`Tree`
- **关键架构精髓**：**Core + Optional Parts**——Core 持有全部状态机与上下文，Parts 仅负责按需组合并直接复用宿主的基础按钮/输入框风格，绝不携带私有皮肤污染宿主主题。

### 4. beUI (`beui.dev`) — 跨端动效语言与四问框架
- **定位**：同时覆盖 Web（React / Next.js + Framer Motion，243 组件）与移动端（React Native + Reanimated，89 组件）的动效与微交互组件库。
- **七大分类全景**：
  - `Components (94)`：含 `Button` 系列（`Base` / `Stateful` / `Magnetic` / `Hold Action` / `Slide Action` / `Expanding Arrow`）、`Action Swap`（`Cascade`/`Blur`/`Roll`）、`Animated Toast Stack`、`Bouncy Accordion`、`Bottom Sheet`、`Morph Popover`、`File Tree`、`Preview Rail`、`Wheel Picker`、`Text Scramble / Shimmer / Reveal`、`Number Ticker`、`Before After Slider` 等
  - `AI Agents (23)`：`Voice Orb`、`Voice Note`、`Context Meter`、`Message Bubble`、`Message Scroller`、`Prompt Input`、`Todo List`、`Code Block`、`Approval Card`、`File Diff`、`Tool Result`、`Streaming Response`、`Image Generation`、`Tool Approval`、`Citations`、`Agent Activity`、`Agent Loading States`、`Reasoning Text`、`Thinking Shimmer`、`Agent Progress`、`AI Sidebar`、`Chat App`
  - `Charts (17)`、`Micro Interactions (28)`、`Sounds (49)`、`Blocks (39)`（含 `Dynamic Island`、`Command Palette`、`Expandable Action Bar`、`Overflow Actions`、`Swipeable List`、`Notification Stack`）
- **核心规范（动效指南）**：
  - **动效四问**：① 高频动作（100×/天）拒绝冗余编舞；② 不能说明空间/输入/状态目的的动效一律删除；③ 物理曲线对号入座（进场 `EASE_OUT`、位移 `EASE_IN_OUT`、进度 `Linear`、手势 `Spring`）；④ `Reduced Motion` 是独立设计态（保留颜色/透明度反馈，移除位移/缩放/视差）。
  - **默认时长 `< 300ms`**：按压 `100–160ms`、浮层/Tooltip `125–200ms`、下拉选择 `150–250ms`、抽屉/弹窗 `200–500ms`。

### 5. Rare UI (`rareui.com`) — 高工艺微交互注册表
- **定位**：注重精致动效工艺与辨识度的开源 shadcn 注册表（GitHub `swamimalode07/rare-ui`）。注：官网直连返回 Vercel 安全检查页，本调研严格遵守规范未绕过检查，通过公开检索与仓库索引核实完整清单。
- **核心分类与亮点**：
  - **AI Kit**：`AI Prompt Box`（底栏紧凑操作行）、`Inline AI Status`（`thinking / researching / analyzing / writing` 阶段图标 + 计时 + 微扫光）、`Web Search`（引用源卡 + 行内引用）、`Streaming Response`、`Model Picker`、`Fluid Orb / Matrix Orb`、`Grid Reveal`（生图加载渐显）
  - **Navigation**：`Bounce Sidebar`、`Proximity Sidebar`、`Hook Sidebar`、`Gooey Nav`、`Scroll Progress`、`Rail TOC`
  - **Inputs & Display**：`Duration Picker`、`OTP Input`、`Delete Button`（防误触）、`Folder`（3D 展开卡）、`Task List`、`Code Block`、`Voice Note`、`GitHub Activity`

### 6. Beautiful UI (`beautifului.dev`) — AI 原生人机协作 20 原语
- **定位**：由 Turbo 产品设计工作室打造的“极精工 AI-Native 20 原语”。
- **完整 20 件套清单**：
  `01 Loading State`（像素格+扫光+耗时）、`02 Thinking`（Steps / Reasoning / Search / Coding 可折叠追踪）、`03 Streaming Text`（内联来源 + 操作栏 + Follow-ups 追问）、`04 Approval Card`（多步审批 `1/3` + 选项 + Skip/Continue）、`05 Tool Chips`（紧凑代码修改/工具调用胶囊）、`06 Task Rows`（运行/失败/完成实时状态 + Capsules/List 双视图）、`07 Chat`、`08 Prompt Bar`（`@` 来源 / `/` 命令 / 模型 / 听写）、`09 Recommendation Card`（带置信度仪表与操作）、`10 Context Cards`（检索知识片段与来源）、`11 Diff Table`、`12 Records Table`、`13 Filter Table`、`14 Sidebar Nav`、`15 Search`、`16 Flowchart`、`17 Insight Cards`、`18 Code Block`（行号 + 统一 Diff）、`19 Fine-tune Card`、`20 Selection Actions`（选中文本交由 Agent 改写）。

### 7. affectUI (`affectui.com`) — 零依赖多 Agent 编排超级库
- **定位**：296 项（180 组件 + 58 页面 + 16 区块 + 31 插画 + 11 动效），单文件自包含、零 Tailwind/动效库依赖、原生内置暗色与减弱动效。
- **最具启发的 AI / 多 Agent 编排组件族**：
  - **编排与追踪**：`Agent Activity Log`、`Agent Branches`（子代理分叉/汇合 Git 图）、`Agent Checkpoints`（会话回退与新分支）、`Agent Crew`（主从实时卡片树）、`Agent Handoff / Handoff Swimlanes`、`Agent Consensus`（多代理共识对比）、`Agent Flame Graph / Trace Waterfall / Critical Path / State Machine`
  - **治理与资源**：`Approval Gates`、`Autonomy Dial`、`Guardrail Funnel`、`Permission Request`、`Context Compaction`、`Context Window`、`Token Budget / Token Flow / Token Forecast`、`Rate Limit Planner`、`Run Controls`、`Diff Timeline`、`Rewind Branches`

### 8. Libraries.dev (`libraries.dev`) — AI 特效微库与投放节制法则
- **定位**：9 个 MIT 单一职责视觉特效包（覆盖 React / SwiftUI / Android）+ 3 个端侧感知模型（`Mood Recognition`、`Voice Position`、`Magnetic UI`）。
- **9 大特效原语**：`Border Beam`、`Thinking Orbs`、`Gooey`、`Voice Glow`、`Voice Ring`、`Distortion Waves`、`Bot Avatars`、`Liquid Metal`、`Image FX`。
- **黄金节制投放法则（直接内化为 Solbraid `SolAiEffectPolicy`）**：
  1. 等待 `< 2 秒`：**不触发任何环境特效**；
  2. 等待 `≥ 2 秒`：显示 **Thinking Indicator（Orbs / Working Arc）**；
  3. 等待 `> 3 秒`：允许在**当前活跃工作容器**上叠加轻量 **Border Beam**；
  4. **禁止双重叠加**：同一元素或相邻视觉元素严禁同时运行两个环境特效。

### 9. Inspora (`inspora.design`) — 前沿视觉品味与交互风向标
- **定位**：按小时更新的手工精选视觉/产品/品牌/动效/3D 灵感归档库（非组件代码库）。
- **高频交互风向参考**：`Hold to Delete`（长按防误触，与 Solbraid 长按 3 秒停止一脉相承）、`Dense AI Agent Dashboard`（高信息密度 Agent 看板）、`UI Simplification Time-lapse`（信息减法）、`Dynamic Island`、`Voice Orb / Orbs Components`、`Linked Panels`、`Source Map Component`、`Deployment Deck Cards`。

---

## 三、从 Web 范式到 Solbraid Jetpack Compose / SDUI 的映射总表

| Web 生态范式 | 代表来源 | Solbraid 原生 Compose / SDUI 对应落点 |
|---|---|---|
| Headless 状态 + Compound Parts | Base UI / Cilo | `com.galiais.agent.ui.ds.SolPrimitives`（状态对象 + 纯判定函数 + 具名槽位 Lambda） |
| OKLCH 成对语义 CSS 变量 | shadcn/ui | `G: GaliaisColors` + `D: GaliaisDesign` + `resolveToneColors(tone, variant)` |
| CVA 变体矩阵 | shadcn/ui | `SolButtonVariant × SolSize × SolTone` + `SolSurfaceRole` 强类型枚举 |
| 动效四问 + 共享曲线 + Reduced Motion | beUI / Rare UI / Base UI | `LocalReducedMotion` + `SolMotionTokens` + `GaliaisMotion` + VSync `AmbientAnimationClock` |
| 触觉/听觉微反馈语言 | beUI | `SolbraidHaptics`（`confirm` / `reject` / `segmentTick` / `threshold` / `clockTick` / `streamTick`） |
| AI 特效节制法则 | Libraries.dev | `SolAiEffectPolicy`（`<2s` 静默 / `≥2s` 指示器 / `>3s` 流光边 / 禁叠双特效） |
| AI 20 原语 & 多 Agent 编排 | Beautiful UI / affectUI / Cilo | `SolAiComponents`（`SolBorderBeam` / `SolThinkingIndicator` / `SolToolChip` / `SolTaskRow` / `SolApprovalFrame` / `SolCitationStrip`） |
| 机器可读 Registry & Agent 发现 | shadcn / beUI / Cilo | `SolComponentRegistry` + `docs/design/component-registry.json`（含 SDUI 节点映射） |
