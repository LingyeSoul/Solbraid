# Solbraid 内置组件库与设计规范（`com.galiais.agent.ui.ds`）

> 本规范面向 Solbraid 原生 Jetpack Compose 界面、插件原生 SDUI 以及聊天内联交互卡片，融合 **Base UI（无样式行为原语）+ shadcn/ui（成对语义令牌与代码自有）+ Cilo（Core/Parts 分层）+ beUI（动效四问与时长矩阵）+ Libraries.dev（AI 特效节制法则）+ Beautiful UI / affectUI / Rare UI（AI-Native 编排原语）** 的核心共识，形成 Solbraid 内部可长期演进的统一组件底座与强制工程约束。

---

## 一、五层组件架构

```text
Layer 4 · Registry & SDUI Bridge   (SolComponentRegistry.kt + docs/design/component-registry.json)
          ↑ 机器可读目录：元数据 / 变体 / 槽位 / 无障碍 / 窄屏规则 / SDUI 映射
Layer 3 · AI-Native & Agent UI     (SolAiComponents.kt)
          ↑ SolBorderBeam / SolThinkingIndicator / SolToolChip / SolTaskRow / SolApprovalFrame / SolCitationStrip
Layer 2 · Core Styled Components   (SolCoreComponents.kt)
          ↑ SolSurface / SolButton / SolIconButton / SolHoldActionButton / SolBadge / SolChip /
            SolActionStrip / SolCard(+Header/Body/Footer) / SolDisclosure / SolCallout / SolKbd / SolEmptyState / SolMeter
Layer 1 · Headless Primitives      (SolPrimitives.kt)
          ↑ SolHoldSpec + resolveSolHoldOutcome / SolDisclosureState / SolSelectionState /
            SolSingleLineText / SolAdaptiveActionRow / Modifier.solPressScale / SolStatusKind
Layer 0 · Tokens & Policies        (SolTokens.kt + Theme.kt + Motion.kt + Haptics.kt)
          ↑ G (GaliaisColors) / D (GaliaisDesign) / LocalReducedMotion / SolMotionTokens /
            SolSpacing / SolTouchTargets / SolAiEffectPolicy / SolTone / SolSize / SolButtonVariant / SolSurfaceRole
```

### 架构原则
1. **代码自有（Open Code）与零冗余依赖**：所有组件均以轻量原生 Jetpack Compose 实现，直接消费 `G`、`D`、`GaliaisMotion`、`AmbientAnimationClock`、`SolbraidHaptics` 与 `GaliaisIcons`，不引入重型外部 UI 框架。
2. **行为与外观分层（Headless First）**：长按防误触判定（`resolveSolHoldOutcome`）、折叠状态（`SolDisclosureState`）、选择状态（`SolSelectionState`）与 AI 特效节制策略（`SolAiEffectPolicy`）均为纯逻辑/状态原语，可脱离视觉层独立单测与复用。
3. **复合槽位优于布尔地狱（Compound Slots）**：复杂卡片与交互框（如 `SolCard`、`SolApprovalFrame`、`SolDisclosure`）使用具名槽位（`header` / `body` / `footer` / `leading` / `trailing` / `actions`），避免堆砌 15+ 布尔开关参数。
4. **单向依赖与渐进迁移**：新组件统一构建在 `com.galiais.agent.ui.ds` 之上；旧页面（`Components.kt` / `UiPrimitives.kt`）保持 100% 兼容，按业务迭代平滑迁入，不做破坏性全量重写。

---

## 二、Layer 0：设计令牌与强制策略

### 2.1 色彩成对语义契约（Paired Surface / Foreground Tokens）
所有组件严禁硬编码 `Color(0xFF...)`，必须通过 `SolTone` + `SolButtonVariant` 或 `SolSurfaceRole` 从 `G: GaliaisColors` 解析：

| `SolTone` | 实心背景 (`Solid`) | 实心前景 | 柔色背景 (`Tonal`) | 柔色前景 | 适用语义 |
|---|---|---|---|---|---|
| `Neutral` | `G.ink` | `G.onInk` | `G.surfaceSubtle` | `G.ink` | 常规操作、次级标签、工具条 |
| `Accent` | `G.accent` | `G.onAccent` | `G.accentContainer` | `G.onAccentContainer` | 主 CTA、激活状态、高亮焦点 |
| `Success` | `G.success` | `G.onSuccess` | `G.successTint` | `G.success` | 完成、通过、新增 diff (`+N`) |
| `Warning` | `G.warning` | `G.onWarning` | `G.warningTint` | `G.warning` | 暂停、风险提示、配额告警 |
| `Danger` | `G.danger` | `G.onDanger` | `G.dangerTint` | `G.danger` | 强制停止、删除、失败、移除 diff (`-M`) |
| `Info` | `G.artifact` | `readableOn(G.artifact)` | `G.artifactTint` | `G.artifact` | 信息说明、产物、引用来源 |

> **对比度铁律**：所有预设（24 套大师预设 × 浅/深双色）下的 `Solid` 与 `Tonal` 前景/背景对均须通过 `ColorEngine.contrastRatio` 校验（常规文本 `≥ 4.5:1`，大字/按钮标签/微章 `≥ 3.0:1`，并在深浅切换与自定义背景图下保持可读性）。

### 2.2 间距、圆角与触控尺寸标尺
所有间距在组件内部通过 `D.space(...)` 响应用户密度档位（紧凑 / 标准 / 舒展）：

| 令牌 | 基准值 | 用途 |
|---|---|---|
| `SolSpacing.Xxs` | `4.dp` | 图标与短标签紧邻间距、组内微距 |
| `SolSpacing.Xs` | `6.dp` | 胶囊内横向间距、紧凑操作条项间距 |
| `SolSpacing.Sm` | `8.dp` | 卡片内紧凑区块间距、按钮组间距 |
| `SolSpacing.Md` | `12.dp` | 卡片默认内边距、行内主次间距 |
| `SolSpacing.Lg` | `16.dp` | 页面水平边距、Sheet 水平内边距 |
| `SolSpacing.Xl` | `24.dp` | 空状态留白、模块分区间距 |

| `SolSize` | 最小高度 | 水平内边距 | 垂直内边距 | 图标尺寸 | 典型场景 |
|---|---|---|---|---|---|
| `Xs` | `26.dp` | `8.dp` | `3.dp` | `12.dp` | 静态徽标、Diff 行内微操作、引用芯片 |
| `Sm` | `32.dp` | `10.dp` | `5.dp` | `14.dp` | 工具条动作、筛选芯片、折叠卡辅助按钮 |
| `Md` | `40.dp` | `14.dp` | `8.dp` | `16.dp` | 标准按钮、表单动作、审批次按钮 |
| `Lg` | `46.dp` | `18.dp` | `11.dp` | `18.dp` | 吸底主 CTA、空状态主按钮、高优先级确认 |

> **等宽数字铁律**：凡随时间、计数、百分比、金额或 token 额度实时跳动的文本（计时器、进度、Diff `+N/-M`、配额百分比），必须附加 `fontFeatureSettings = "tnum"`，彻底消除字符宽度抖动导致的布局横跳。

---

## 三、动效、触觉与减弱动效规范（对标 beUI + Base UI + Libraries.dev）

### 3.1 动效四问门禁（新增任何动画前必答）
1. **频率检查**：用户每天触发数十上百次的动作（发送、点击胶囊、折叠、切换 Tab）必须利落克制（`≤ 180ms`）；仅低频关键时刻（长按强制停止确认、页面切换、重要空态）允许更丰富的物理反馈。
2. **明确目的**：动效必须承担四项职责之一——**解释空间关系 / 确认用户输入 / 表达运行状态 / 柔和内容切换**。无法说明目的的装饰动画一律删除。
3. **物理曲线匹配**：
   - 进场 / 弹出：`SolMotionTokens.EaseOut`（`GaliaisMotion.SnappyEaseOut` / `NavEasing`）
   - 屏幕内元素位移动画：`SolMotionTokens.EaseInOut`（`CubicBezierEasing(0.4f, 0f, 0.2f, 1f)`）
   - 按压物理反馈：`SolMotionTokens.PressSpring`（`GaliaisMotion.BouncyPressSpring`）
   - 布局/选区连续过渡：`SolMotionTokens.LayoutSpring`（`spring(dampingRatio = 0.85f, stiffness = 700f)`）
   - 进度/倒计时：`LinearEasing`
4. **减弱动效是一等设计态（`LocalReducedMotion`）**：
   - `GaliaisTheme` 自动读取系统 `Settings.Global.ANIMATOR_DURATION_SCALE == 0f` 并向整棵子树提供 `LocalReducedMotion`。
   - 开启减弱动效时：**禁止位移、缩放、摇晃、流光循环与连续旋转**；**保留颜色变化、透明度淡变、静态进度环与清晰文字状态**。
   - 所有持续型环境动效必须通过 `rememberAmbientElapsedMsState` 订阅全局共享 `AmbientAnimationClock`（自动在离页 / 退后台 / `LocalReducedMotion` 时降为 0 FPS），**严禁在组件内裸写 `rememberInfiniteTransition()`**。

### 3.2 交互时长标尺（默认 `< 300ms`）
| 交互类型 | 令牌常量 | 时长 |
|---|---|---|
| 按压/颜色瞬时响应 | `SolMotionTokens.PRESS_MS` | `110ms` |
| 芯片/微章状态切换 | `SolMotionTokens.MICRO_MS` | `150ms` |
| Tooltip / Popover / 浮层 | `SolMotionTokens.POPOVER_MS` | `180ms` |
| 折叠展开 / 下拉选择 | `SolMotionTokens.EXPAND_MS` | `210ms` |
| 页面推入/推出转场 | `SolMotionTokens.NAV_MS` | `260ms` |

### 3.3 AI 视觉特效节制策略（`SolAiEffectPolicy`）
严格内化 `Libraries.dev` 投放法则，防止多 Agent 界面变成“跑马灯”：
- **等待 `< 2000ms`**（`SolAiEffectPolicy.THINKING_THRESHOLD_MS`）：`SolAiEffectLevel.NONE`（保持平静，不出现呼吸球/流光）。
- **等待 `2000ms .. 3000ms`**：`SolAiEffectLevel.THINKING_INDICATOR`（允许 `SolThinkingIndicator`：点阵球 / 工作细弧 / 微扫光）。
- **等待 `> 3000ms`**（`SolAiEffectPolicy.BORDER_BEAM_THRESHOLD_MS`）：`SolAiEffectLevel.BORDER_BEAM`（允许在**当前唯一活跃工作卡片/输入框**启用 `Modifier.solBorderBeam`）。
- **单特效互斥原则**：`SolAiEffectPolicy.shouldAllowSecondaryEffect(siblingHasAmbientEffect = true)` 恒返回 `false`——同一组件及紧邻卡片严禁叠加第二个环境特效。

### 3.4 触觉反馈语义映射
所有高价值交互必须通过 `rememberSolbraidHaptics()` 触发分级语义震动：
- `confirm()`：发送、批准、复制、轻按暂停、成功确认
- `reject()`：长按强制停止、拒绝审批、删除确认、错误拦截
- `segmentTick()`：分段控件、模式切换、模型选择、长按每秒刻度
- `threshold()`：越过手势阈值、回底点击
- `clockTick()`：轻按折叠展开、编辑、次级开关

---

## 四、移动端窄屏抗挤压与无障碍硬约束

### 4.1 窄屏抗挤压契约（按 `320dp` 屏宽 × `1.3x` 字体缩放验算）
1. **单行防竖排铁律**：所有按钮、胶囊、徽标、微操作条、计数统计（`+162 -2`、`展开(12行)`、`复制`、`exit 0`）必须使用 `SolSingleLineText` 或显式设置 `maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis`——彻底杜绝出现“复\n制”竖排折字。
2. **双行分层原则**：卡片头部同时存在**可变长标题 + 统计徽标 + 多个动作按钮（≥2 个）**时，禁止塞进同一条固定 `Row`：
   - **第一行（信息行）**：图标 + 标题（`Modifier.weight(1f)` + 单行省略）+ 不可折行短统计；
   - **第二行（动作条）**：使用 `SolActionStrip`（支持 `horizontalScroll` 或 `FlowRow` 折行），确保窄屏下所有按钮清晰可点、永不截断消失。
3. **长按防误触三态契约**（适用于停止、删除、清空等高危操作）：
   - 必须通过 `SolHoldSpec` + `resolveSolHoldOutcome` 统一判定：轻按（`< holdDurationMs` 且在控件内松手）走安全短按动作或提示；按满 `holdDurationMs` 立即触发危险动作并标记已触发（松手不重复）；中途拖出或系统取消触发 `CANCELLED`；
   - 必须为 TalkBack 屏幕阅读器提供 `CustomAccessibilityAction` 作为无障碍替代路径。

### 4.2 无障碍（Accessibility）底线
- 所有可交互元素显式声明 `Role`（`Role.Button` / `Role.Tab` / `Role.Checkbox` / `Role.Switch`）。
- 图标按钮与非文字状态必须提供准确中文 `contentDescription`；展开/选中/长按态需补充 `stateDescription`。
- 禁用态保持视觉降噪（`alpha = 0.52f`）并标记 `semantics { disabled() }`。

---

## 五、Layer 4：组件目录与未来扩展流程

### 5.1 新建组件的 6 步准入清单
以后在 Solbraid 中灵活设计与实现任意新组件（含聊天卡片、多 Agent 可视化、设置面板或插件 SDUI 节点）时，遵循以下固定流程：
1. **定层归属**：先判断能否用 Layer 1/2 现有原语（`SolCard` / `SolActionStrip` / `SolMeter` / `SolDisclosure` / `SolButton`）组合完成；确需新原语再按层级写入 `SolPrimitives` / `SolCoreComponents` / `SolAiComponents`。
2. **令牌接入**：颜色仅从 `G` 或 `resolveToneColors` 获取；圆角/边框/间距仅从 `D` 与 `SolSpacing` 获取；动效仅从 `SolMotionTokens` / `GaliaisMotion` 获取。
3. **窄屏自检**：验证 `320dp` 宽度下标题、数据、动作条零竖排、零截断、零挤压。
4. **减弱动效与省电自检**：环境动画走 `AmbientAnimationClock` 且响应 `LocalReducedMotion`。
5. **注册入库**：在 `SolComponentRegistry.kt` 与 `docs/design/component-registry.json` 登记元数据（含 `sduiNodeTypes` 映射，便于插件与 AI Agent 检索调用）。
6. **单测护航**：纯状态/策略/对比度逻辑必须在 `SolDesignSystemTest.kt` 覆盖 JUnit 断言。

### 5.2 SDUI 双向协同约定
`PluginSduiRenderer.kt` 与 `SduiExtendedNodes.kt` 中的声明式 JSON 节点（如 `card`、`button`、`badge`、`callout`、`meter`/`progress`、`accordion`、`stepper`、`diff`、`chips`、`approval`）应逐步以 `com.galiais.agent.ui.ds` 作为唯一底层渲染组件，使宿主原生页面、第三方插件页面与聊天气泡内联卡片天然保持 100% 视觉与交互一致性。

---

## 六、扩展包 A / B / C 专项工程约束（v1.1.0 全能力版）

### 6.1 扩展包 A：表单、选择与浮层约束
- **聚焦与输入纯洁性**：`SolTextInput` / `SolOtpField` / `SolNumberField` 直接联动 `D.fieldShape`、`D.borderFocused` 与 `G.accent`/`G.danger`，杜绝多套输入边框皮肤并存。
- **有界通知栈**：`SolToastController` 强制去重并限制同时可见条数（默认 `maxVisible = 3`），支持横向轻扫 + 阈值震动快速关闭，避免堆叠遮挡主操作区。
- **可检索注册表协同**：`SolCombobox` 与 `SolCommandPalette` 均抽离纯过滤函数（`filterSolOptions` / `filterSolCommands`），兼顾多选标签条自动换行与窄屏单行防挤压。

### 6.2 扩展包 B：手势物理与多 Agent 拓扑画布约束
- **手势与无障碍双通道铁律**：凡包含滑动或拖拽手势的组件（`SolSwipeRevealRow`、`SolSortableList`、`SolCompareSlider`），**必须同步提供点按按钮或 TalkBack `CustomAccessibilityAction`**，严禁单靠复杂手势才能完成任务。
- **拓扑数据结构规范化**：`layoutSolBranchGraph` 与 `computeSolWaterfallBars` 作为纯函数先行校验边界（空集合、负数 lane、0ms 短暂跨度均安全归一化且保留最小可见宽度），并与 `SolSingleLineText` + `tnum` 协同保障窄屏下标签与耗时永不重叠。
- **视口安全钳位**：`SolFlowchartCanvas` 通过 `clampSolCanvasViewport` 锁定缩放倍数 `[0.5x, 2.2x]` 与平移范围，并提供一键「重置视角」。

### 6.3 扩展包 C：AGSL 高阶视觉特效、声纹与轻音效约束
- **Android 全版本兼容与安全降级**：
  - `SolFluidOrb` 与 `Modifier.solLiquidSheen` 在 Android 13（API 33+）启用 `RuntimeShader (AGSL)`；在 Android 9–12（API 28–32，兼容 `minSdk = 28`）自动降级为多层径向/线性渐变绘制，并全程包在 `runCatching` 中防止个别 GPU 驱动异常崩溃。
  - 所有持续帧全部挂接全局共享 `AmbientAnimationClock`，并与 `LocalReducedMotion` + `SolAiEffectPolicy` 强联动。
- **零资源膨大微音效**：`SolSoundKit` 使用纯 Kotlin 正弦扫频 + 平滑包络（`synthesizeSolTonePcm`）合成 16-bit 短音，并通过 `LocalSolSoundEnabled` 默认关闭（`false` opt-in），确保安静场景与高频工作流零打扰。

---

## 七、设计规范 v2.0 — 几何同心度、浮层纪律与单内核控件标尺

> 为彻底杜绝「组件各自为政、高圆角下列表行膨胀成香肠胶囊、锚定菜单铺满屏幕加脏灰遮罩、新旧组件（`Galiais*` / `Sol*`）视觉分裂」等问题，v2.0 将以下硬约束固化为**代码令牌 + 单元测试守卫**，全站强制生效。

### 7.1 五阶有界同心圆角体系（`GaliaisDesign`，`Theme.kt`）
所有圆角均随主题 `corner` 系数微调，但**每一层级必须有严格上限**，且嵌套组件严格遵守 `R_inner = max(minR, R_outer - padding)` 同心公式：

| 层级 | 令牌 | 硬件风 (`hardware_tactile`) | 常规主题区间 / 上限 | 适用对象与同心规则 |
|---|---|---|---|---|
| **R0 微件** | `D.microRadius` / `D.microShape` | `3.dp` | `4.dp .. 7.dp` | 静态元信息徽标（`TagPill` 不可点击、`SolBadge`、`EngineLabel`）、复选框本体 |
| **R1 控件** | `D.controlRadius` / `D.controlShape` | `5.dp` | `4.dp .. 11.dp` | 紧凑操作按钮（`CompactActionButton`）、可点击标签、文件夹图标底块、卡片内嵌按钮 |
| **R1.5 输入框** | `D.fieldRadius` / `D.fieldShape` | `5.dp` | `≤ 12.dp` | 单行/多行文本输入框（`GaliaisTextField` / `SolTextInput`）、下拉选择框（`PickerField`） |
| **R2 锚定浮层** | `D.popupRadius` / `D.popupShape` | `6.dp` | `6.dp .. 14.dp` | 下拉菜单、溢出操作菜单、锚定弹出卡片；菜单行 `D.menuRowRadius = (popupRadius - 5.dp).coerceAtLeast(4.dp)` 严格同心 |
| **R2 卡片容器** | `D.cardRadius` / `D.cardShape` | `≤ 8.dp` | `≤ 16.dp` | 列表卡片与内容卡片（封顶 `16.dp`，彻底杜绝 `corner=1.5` 时普通列表行膨胀成圆管） |
| **R2 分段轨道** | `D.segmentedOuterRadius` | `6.dp` | `≤ 14.dp` | 分段栏与可滚标签栏；滑动高亮项 `D.segmentedInnerShape = (outer - 3.dp).coerceAtLeast(3.dp)` 严格同心 |
| **R3 模态大容器** | `D.dialogShape` / `D.sheetShape` / `D.composerShape` | `8.dp` / `10.dp` / `8.dp` | `≤ 24.dp` / `≤ 26.dp` / `≤ 26.dp` | 弹窗、底部抽屉、底部对话输入框；悬浮导航栏 `D.floatingNavInnerShape` 扣减 `4.dp` 轨道内边距保持同心 |

### 7.2 浮层表面、阴影与遮罩纪律（`SolPopoverSurfaceTokens`）
1. **轻量锚定菜单禁止全屏黑灰遮罩**：`InWindowAnchoredPopoverLayer` 使用透明外部点击拦截层（点击空白关闭，绝不叠加全屏压暗灰幕），防止在浅色/暖纸主题上把底层内容染脏；仅模态弹窗（`AlertDialog`）与底部抽屉（`ModalBottomSheet`）使用背景压暗。
2. **纸张调和浮层表面（`resolveSolPopoverSurfaceTokens`）**：浅色模式采用 `lerp(G.surface, Color.White, 0.42f)`（保持纸张暖色/冷色和谐而非刺眼纯白），深色模式使用 `G.surfaceElevated`，配 `0.75.dp` 精致描边（`borderStrong` 浅色 `0.42f` / 深色 `0.72f`）与柔和定向阴影。
3. **紧凑自适应宽度（Shrink-Wrap）**：
   - 上下文/溢出菜单（`GaliaisDropdownMenu` 默认 `matchAnchorWidth = false`、`SolPopover` / `SolMenu`）通过内层 `Column(Modifier.width(IntrinsicSize.Max))` 按内容自然贴合，宽度严格约束在 `SolControlSpec.MenuMinWidth (164.dp) .. SolControlSpec.MenuMaxWidth (248.dp)`，**严禁撑满 85% 屏宽**；
   - 表单下拉选择（`matchAnchorWidth = true`）严格对齐锚点选择框等宽；
   - 靠右触发器（如行尾 `...`）自动右对齐锚点，且入场缩放锚点 `TransformOrigin` 同步对齐至右上/右下角（`pivotX = 0.88f`），避免从左上角漂移展开；
   - 菜单分组分隔线统一使用内缩 `MenuDivider()`（左右各缩 `10.dp`、上下 `3.dp`），禁止拉满边缘的粗硬横线。

### 7.3 全站单内核控件标尺（`SolControlSpec`，`SolTokens.kt`）
`Components.kt` 中的 `GaliaisSwitch` / `GaliaisCheckbox` / `GaliaisRadio` / `GaliaisSlider` **必须直接委托** `SolControlsAndNavigation.kt` 的单一视觉内核（`SolSwitchVisual` / `SolCheckboxVisual` / `SolRadioVisual` / `SolSlider`）；`SegmentedPillBar` / `GaliaisScrollableTabBar` / `SolSegmentedControl` **共享同一套 `resolveSolSegmentedTokens(G, D)` 与单一滑动指示器**，彻底消灭新旧双套皮肤：

| 控件 | 核心几何标尺（`SolControlSpec`） | 交互与视觉铁律 |
|---|---|---|
| **Switch** | 轨道 `42×24.dp` · 滑块 `18.dp` · 呼吸边距 `3.dp` · 按压伸展 `21.dp` · 触控高 `36.dp` | GPU `translationX` 零重排平滑位移动画 + `segmentTick` 触觉；零裸 M3 `Switch` |
| **Checkbox** | 视觉 `18.dp`（`D.microShape`）· 对勾 `12.dp` · 独立触控热区 `36.dp` | 选态实心强调色 + 弹簧缩放入场；零裸 M3 `Checkbox` |
| **Radio** | 视觉 `18.dp`（正圆）· 内核圆点 `7.dp` · 独立触控热区 `36.dp` | 选态实心强调色底 + 高对比内核点；零裸 M3 `RadioButton` |
| **Slider** | 连续轨道高 `4.dp` · 滑块半径 `8.dp`（直径 `16.dp`）· 最小触控高 `32.dp` | 按压微放大 + 步进触觉；零裸 M3 `Slider` |
| **Menu / Popover** | 宽 `164..248.dp` · 外内边距 `5.dp` · 行高 `≥ 38.dp` · 图标槽 `18.dp`（图标 `15.dp`）· 行距 `1.dp` | 单行防折行 + `D.menuRowShape` 同心圆角 + 平滑按压高亮 + `MenuDivider()` |
| **Segmented / Tabs** | 轨道项高 `34.dp`（紧凑 `29.dp`）· 轨道内边距 `3.dp` · 项间距 `3.dp` | 零子组合单一滑动胶囊/底线指示器，禁止双份重叠高亮与离场残影 |

### 7.4 静态标签与可交互控件视觉语法分离
严禁「静态徽标长得和可点按钮一模一样」导致可点击性模糊：
- **静态元信息标签**（如 `HEAD`、`委派`、`10`、状态徽章、`EngineLabel`）：固定使用 **R0 `D.microShape`**（小圆角矩形）、紧凑字号（`11.sp` + `tnum`）与柔和中性/语义浅底，**绝不使用全圆胶囊**。
- **筛选芯片**（`SelectableChip`）：统一最小高度 `32.dp`、`D.chipShape`、`tnum` 计数，横向滚动条右/左边缘配柔和透明渐变淡出（`CompositingStrategy.Offscreen + BlendMode.DstIn`），避免硬切截断半个字符。
- **紧凑动作按钮 / 可点击标签**（`CompactActionButton` / 可点击 `TagPill`）：使用 **R1 `D.controlShape`**、明确最小点击高度（`32.dp` / `30.dp`）、带按压微缩反馈与触觉确认。
- **主/次级按钮**（`PrimaryPillButton` / `SecondaryPillButton`）：统一 `40.dp` 高度、`D.buttonShape`、单行防竖排。
- **无裸 Material 3 旧控件零回退**：全仓禁止直接调用 M3 `Switch` / `Checkbox` / `RadioButton` / `Slider` / `DropdownMenu` / `DropdownMenuItem` / `CircularProgressIndicator` / `LinearProgressIndicator` / `AlertDialog` / `ExtendedFloatingActionButton` / `Button` / `OutlinedButton` / `TextButton`（均由 `SolDesignSystemTest` 持续守卫）。
