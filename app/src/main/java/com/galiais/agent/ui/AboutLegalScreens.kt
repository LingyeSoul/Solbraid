package com.galiais.agent.ui

import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import com.galiais.agent.ui.ds.SolMotionTokens
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val SOLBRAID_REPO_URL = "https://github.com/LingyeSoul/Solbraid"
private const val SOLBRAID_LICENSE_URL = "$SOLBRAID_REPO_URL/blob/main/LICENSE"

internal fun openExternalBrowserUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "没有可打开此链接的应用", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(context, "系统限制了外部链接的打开", Toast.LENGTH_SHORT).show()
    }
}

private data class LegalClause(val title: String, val body: String)

private val USER_AGREEMENT_CLAUSES = listOf(
    LegalClause(
        title = "适用范围",
        body = "Solbraid 项目代码采用 AGPL-3.0 许可证。请在使用前阅读本协议，继续使用即表示同意。",
    ),
    LegalClause(
        title = "本地运行与第三方服务",
        body = "Linux 工作区和本地终端在手机上运行，SSH 命令在远程主机上执行。使用在线模型需自行登录或配置服务商，并遵守相应的条款、计费规则。相关费用由您承担。",
    ),
    LegalClause(
        title = "权限与操作责任",
        body = "启用 Root、Shizuku、无障碍、通知监听、SSH 或本机构建后，已授权的操作可能读取数据、修改文件或更改设备状态。执行前请核对目标、命令和权限。因误操作或不当授权造成的数据丢失、设备异常或服务中断，由操作者承担责任。",
    ),
    LegalClause(
        title = "第三方扩展",
        body = "插件、MCP 服务、技能、子代理和脚本可在获授权的范围内执行操作。第三方扩展由其提供者负责，请在启用前核对来源和权限。",
    ),
    LegalClause(
        title = "数据与隐私",
        body = "会话和工作区保存在本机。应用使用 Android Keystore 保护由其管理的敏感凭据。使用在线模型、SSH、远程仓库或扩展时，相关数据会发送至所连接的服务。Solbraid 不设广告或集中遥测服务，不出售用户数据。",
    ),
    LegalClause(
        title = "免责声明与条款更新",
        body = "本软件按现状提供，不作明示或默示担保，包括适销性、特定用途适用性和不侵权担保。采用 AI 生成的代码或命令前，请自行审查和测试。协议更新后会在本页公布。",
    ),
)

/** 用户协议子页面。 */
@Composable
fun UserAgreementScreen(snackbar: SnackbarHostState? = null, onBack: () -> Unit) {
    SubPageScaffold(title = "用户协议", onBack = onBack, snackbar = snackbar) {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                USER_AGREEMENT_CLAUSES.forEachIndexed { idx, clause ->
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(clause.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text(clause.body, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, lineHeight = 20.sp)
                    }
                    if (idx < USER_AGREEMENT_CLAUSES.lastIndex) {
                        Hairline()
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

private data class OpenSourceEntry(
    val name: String,
    val license: String,
    val copyright: String,
    val url: String,
    val notice: String,
)

private val APACHE_2_SHORT = """
Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License. You may obtain a copy of the License at:

https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
""".trimIndent()

private val BSD_NOTICE = """
Redistribution and use in source and binary forms, with or without modification, are permitted provided that the copyright notice, list of conditions, and disclaimer are retained. THIS SOFTWARE IS PROVIDED "AS IS" WITHOUT WARRANTY OF ANY KIND.
""".trimIndent()

private val MIT_NOTICE = """
Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files, to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, subject to inclusion of the copyright and permission notice.
""".trimIndent()

private val OPEN_SOURCE_ENTRIES = listOf(
    OpenSourceEntry(
        name = "Jetpack Compose / AndroidX / Material 3",
        license = "Apache-2.0",
        copyright = "Copyright (C) The Android Open Source Project",
        url = "https://developer.android.com/jetpack",
        notice = APACHE_2_SHORT,
    ),
    OpenSourceEntry(
        name = "Kotlin & kotlinx.coroutines",
        license = "Apache-2.0",
        copyright = "Copyright (C) JetBrains s.r.o. and Kotlin Programming Language contributors",
        url = "https://github.com/JetBrains/kotlin",
        notice = APACHE_2_SHORT,
    ),
    OpenSourceEntry(
        name = "CommonMark Java",
        license = "BSD-2-Clause",
        copyright = "Copyright (C) Atlassian Pty Ltd and CommonMark Java contributors",
        url = "https://github.com/commonmark/commonmark-java",
        notice = BSD_NOTICE,
    ),
    OpenSourceEntry(
        name = "models.dev",
        license = "MIT",
        copyright = "Copyright (C) 2025 models.dev",
        url = "https://models.dev",
        notice = MIT_NOTICE,
    ),
    OpenSourceEntry(
        name = "JSch (mwiede fork)",
        license = "BSD-3-Clause / ISC",
        copyright = "Copyright (C) ymnk, JCraft, Inc. & Matthias Wiedemann",
        url = "https://github.com/mwiede/jsch",
        notice = "JSch 和 JZlib 使用 BSD 许可证；jBCrypt 使用 ISC 许可证。详见项目中的 LICENSE.txt、LICENSE.JZlib.txt 和 LICENSE.jBCrypt.txt。",
    ),
    OpenSourceEntry(
        name = "Bouncy Castle Crypto APIs",
        license = "MIT-style",
        copyright = "Copyright (C) 2000 - 2026 The Legion of the Bouncy Castle Inc.",
        url = "https://www.bouncycastle.org/license.html",
        notice = MIT_NOTICE,
    ),
    OpenSourceEntry(
        name = "Shizuku API & Provider",
        license = "MIT",
        copyright = "Copyright (C) RikkaW / Shizuku contributors",
        url = "https://github.com/RikkaApps/Shizuku-API/blob/master/LICENSE",
        notice = MIT_NOTICE,
    ),
    OpenSourceEntry(
        name = "Cascadia Code / CascadiaMonoNF",
        license = "OFL-1.1",
        copyright = "Copyright (C) Microsoft Corporation & Nerd Fonts contributors",
        url = "https://github.com/microsoft/cascadia-code",
        notice = "Licensed under the SIL Open Font License, Version 1.1 (https://openfontlicense.org). The Font Software may be freely embedded, modified, and redistributed under OFL-1.1 terms.",
    ),
    OpenSourceEntry(
        name = "PRoot & talloc",
        license = "GPL-2.0+ / LGPL-3.0+",
        copyright = "Copyright (C) STMicroelectronics / Termux PRoot & Samba talloc contributors",
        url = "https://github.com/termux/proot",
        notice = "PRoot is distributed under the GNU General Public License v2.0 or later; talloc is distributed under the GNU Lesser General Public License v3.0 or later.",
    ),
    OpenSourceEntry(
        name = "Node.js & Ubuntu Base Rootfs",
        license = "MIT / Open Source",
        copyright = "Copyright (C) OpenJS Foundation, Node.js contributors & Canonical / Ubuntu community",
        url = "https://nodejs.org",
        notice = "Node.js is licensed under the MIT License; Ubuntu 24.04 base userland packages are governed by their respective open-source licenses included in /usr/share/doc/*/copyright.",
    ),
    OpenSourceEntry(
        name = "ripgrep (rg)",
        license = "MIT / Unlicense",
        copyright = "Copyright (C) Andrew Gallant (BurntSushi)",
        url = "https://github.com/BurntSushi/ripgrep",
        notice = MIT_NOTICE,
    ),
    OpenSourceEntry(
        name = "Go Standard Library & golang.org/x/sys",
        license = "BSD-3-Clause",
        copyright = "Copyright (C) The Go Authors",
        url = "https://go.dev",
        notice = BSD_NOTICE,
    ),
    OpenSourceEntry(
        name = "android-shmem (libandroid-shmem)",
        license = "Apache-2.0",
        copyright = "Copyright (C) Termux & pelya contributors",
        url = "https://github.com/termux/libandroid-shmem",
        notice = APACHE_2_SHORT,
    ),
    OpenSourceEntry(
        name = "xterm.js",
        license = "MIT",
        copyright = "xterm.js contributors",
        url = "https://github.com/xtermjs/xterm.js/blob/master/LICENSE",
        notice = MIT_NOTICE,
    ),
)

/** 开放源代码许可子页面。 */
@Composable
fun OpenSourceLicensesScreen(snackbar: SnackbarHostState? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    var expandedNames by remember { mutableStateOf<Set<String>>(emptySet()) }

    SubPageScaffold(title = "开源许可", onBack = onBack, snackbar = snackbar) {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Solbraid", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink, modifier = Modifier.weight(1f))
                    TagPill("AGPL-3.0", fg = G.accent, bg = G.accentContainer)
                }
                Text(
                    "Copyright (C) 2026 GALIAIS / Solbraid Contributors",
                    fontFamily = Mono,
                    fontSize = 12.sp,
                    color = G.inkMuted,
                )
                SecondaryPillButton("查看许可证全文", onClick = { openExternalBrowserUrl(context, SOLBRAID_LICENSE_URL) })
            }
        }

        SectionLabel("第三方开源组件")
        CrispCard(padding = PaddingValues(0.dp)) {
            OPEN_SOURCE_ENTRIES.forEachIndexed { index, entry ->
                val expanded = entry.name in expandedNames
                val chevronRot by animateFloatAsState(
                    targetValue = if (expanded) 90f else 0f,
                    animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.EXPAND_MS, LocalReducedMotion.current)),
                    label = "oss_chevron",
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            expandedNames = if (expanded) expandedNames - entry.name else expandedNames + entry.name
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                        }
                        TagPill(entry.license, fg = G.inkMuted, bg = G.surfaceSubtle)
                        Icon(
                            GaliaisIcons.ChevronRight,
                            contentDescription = if (expanded) "收起" else "展开",
                            tint = G.inkSubtle,
                            modifier = Modifier.size(16.dp).rotate(chevronRot),
                        )
                    }
                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp)
                                .clip(D.shape(8.dp))
                                .background(G.surfaceSubtle)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(entry.copyright, style = MaterialTheme.typography.bodySmall, color = G.ink)
                            Text(entry.notice, style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                            SecondaryPillButton("查看上游资料", onClick = { openExternalBrowserUrl(context, entry.url) })
                        }
                    }
                }
                if (index < OPEN_SOURCE_ENTRIES.lastIndex) {
                    Hairline(Modifier.padding(start = 14.dp))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}
