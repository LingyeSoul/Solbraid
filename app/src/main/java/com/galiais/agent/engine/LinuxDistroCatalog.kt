package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

/** 单个发行版的具体版本条目（支持预设版本、镜像站在线拉取与用户手动输入的任意版本号）。 */
@Immutable
data class LinuxDistroVersion(
    val version: String,
    val label: String,
    /** LXC 镜像站上的发行版目录名，如 noble / bookworm / 3.21 / 45 / current */
    val lxcRelease: String,
    /** OCI 镜像回退标签，如 24.04 / bookworm-slim / 3.21 / 45 */
    val ociTag: String = version,
    val approxSizeMb: Int = 55,
    val isMusl: Boolean = false,
    /** LXC 镜像站上的变体目录名，通常为 default，Void musl 为 musl，Gentoo 为 openrc / systemd */
    val lxcVariant: String = "default",
    val directUrlArm64: String = "",
    val directUrlX86_64: String = "",
)

/** 一级发行版家族，每个发行版下可自由选择不同版本号或输入任意版本。 */
@Immutable
data class LinuxDistroFamily(
    val distroId: String,
    val name: String,
    val summary: String,
    val pkgManager: String,
    val defaultShell: String = "/bin/bash",
    val isMusl: Boolean = false,
    val caCertPath: String = "/etc/ssl/certs/ca-certificates.crt",
    /** LXC 镜像索引上的发行版标识 */
    val lxcDistroKey: String = distroId,
    /** OCI 镜像默认仓库（当某自定义版本不在 LXC 目录中时自动回退拉取） */
    val ociRepo: String = distroId,
    val versions: List<LinuxDistroVersion>,
)

/** 扁平化解析后的发行版与版本安装规格（兼容既有调用方与任意自定义版本号）。 */
@Immutable
data class LinuxDistroPreset(
    val id: String,
    val distroId: String,
    val version: String,
    val label: String,
    val summary: String,
    val pkgManager: String,
    val defaultShell: String,
    val isMusl: Boolean = false,
    val caCertPath: String = "/etc/ssl/certs/ca-certificates.crt",
    val lxcDistroKey: String = distroId,
    val lxcRelease: String = version,
    val lxcVariant: String = "default",
    val defaultOciRef: String,
    val rootfsUrlArm64: String,
    val rootfsUrlX86_64: String,
    val fallbackUrlArm64: String = "",
    val fallbackUrlX86_64: String = "",
    val approxSizeMb: Int,
)

/**
 * 全发行版多版本目录：
 * - 一级选择发行版（覆盖 Ubuntu / Debian / Alpine / Fedora / Arch / Kali / Rocky / Alma / CentOS / openSUSE / Void / Devuan / Gentoo / Oracle / openEuler / Amazon / OpenWrt）
 * - 二级选择该发行版的任意版本号，同时支持刷新镜像站在线版本与手动输入任意自定义版本号。
 */
object LinuxDistroCatalog {
    val FAMILIES: List<LinuxDistroFamily> = listOf(
        LinuxDistroFamily(
            distroId = "ubuntu",
            name = "Ubuntu",
            summary = "生态完善的主流开发发行版，覆盖最新常规版与多代 LTS",
            pkgManager = "apt",
            defaultShell = "/bin/bash",
            lxcDistroKey = "ubuntu",
            ociRepo = "ubuntu",
            versions = listOf(
                LinuxDistroVersion("26.10", "26.10 Stonking", "stonking", "26.10", 34),
                LinuxDistroVersion("26.04", "26.04 LTS", "resolute", "26.04", 32),
                LinuxDistroVersion(
                    "24.04", "24.04 LTS", "noble", "24.04", 30,
                    directUrlArm64 = "https://partner-images.canonical.com/oci/noble/current/ubuntu-noble-oci-arm64-root.tar.gz",
                    directUrlX86_64 = "https://partner-images.canonical.com/oci/noble/current/ubuntu-noble-oci-amd64-root.tar.gz",
                ),
                LinuxDistroVersion(
                    "22.04", "22.04 LTS", "jammy", "22.04", 29,
                    directUrlArm64 = "https://partner-images.canonical.com/oci/jammy/current/ubuntu-jammy-oci-arm64-root.tar.gz",
                    directUrlX86_64 = "https://partner-images.canonical.com/oci/jammy/current/ubuntu-jammy-oci-amd64-root.tar.gz",
                ),
                LinuxDistroVersion("20.04", "20.04 LTS", "focal", "20.04", 28),
            ),
        ),
        LinuxDistroFamily(
            distroId = "debian",
            name = "Debian",
            summary = "轻量稳定、内存占用低，涵盖 Forky、Trixie、Bookworm、Bullseye 与 Sid",
            pkgManager = "apt",
            defaultShell = "/bin/bash",
            lxcDistroKey = "debian",
            ociRepo = "debian",
            versions = listOf(
                LinuxDistroVersion("14", "14 Forky", "forky", "forky-slim", 50),
                LinuxDistroVersion("13", "13 Trixie", "trixie", "trixie-slim", 48),
                LinuxDistroVersion("12", "12 Bookworm", "bookworm", "bookworm-slim", 45),
                LinuxDistroVersion("11", "11 Bullseye", "bullseye", "bullseye-slim", 42),
                LinuxDistroVersion("sid", "Sid", "sid", "sid-slim", 50),
            ),
        ),
        LinuxDistroFamily(
            distroId = "alpine",
            name = "Alpine Linux",
            summary = "基于 musl 的超轻量发行版，自动挂载只读 glibc 兼容层",
            pkgManager = "apk",
            defaultShell = "/bin/sh",
            isMusl = true,
            lxcDistroKey = "alpine",
            ociRepo = "alpine",
            versions = listOf(
                LinuxDistroVersion("3.25", "3.25", "3.25", "3.25", 4, isMusl = true),
                LinuxDistroVersion("3.24", "3.24", "3.24", "3.24", 4, isMusl = true),
                LinuxDistroVersion("3.23", "3.23", "3.23", "3.23", 4, isMusl = true),
                LinuxDistroVersion("3.22", "3.22", "3.22", "3.22", 4, isMusl = true),
                LinuxDistroVersion("3.21", "3.21", "3.21", "3.21", 4, isMusl = true),
                LinuxDistroVersion("3.20", "3.20", "3.20", "3.20", 4, isMusl = true),
                LinuxDistroVersion("edge", "Edge", "edge", "edge", 4, isMusl = true),
            ),
        ),
        LinuxDistroFamily(
            distroId = "fedora",
            name = "Fedora",
            summary = "前沿 Linux 工具链与 DNF 包管理，自动适配 CA 证书路径",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "fedora",
            ociRepo = "fedora",
            versions = listOf(
                LinuxDistroVersion("45", "45", "45", "45", 90),
                LinuxDistroVersion("44", "44", "44", "44", 88),
                LinuxDistroVersion("43", "43", "43", "43", 86),
                LinuxDistroVersion("42", "42", "42", "42", 85),
                LinuxDistroVersion("41", "41", "41", "41", 84),
            ),
        ),
        LinuxDistroFamily(
            distroId = "arch",
            name = "Arch Linux",
            summary = "滚动更新、前沿软件包与 pacman 高速管理",
            pkgManager = "pacman",
            defaultShell = "/bin/bash",
            lxcDistroKey = "archlinux",
            ociRepo = "archlinux",
            versions = listOf(
                LinuxDistroVersion(
                    "rolling", "Rolling", "current", "latest", 180,
                    directUrlArm64 = "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                    directUrlX86_64 = "https://mirrors.tuna.tsinghua.edu.cn/archlinux/iso/latest/archlinux-bootstrap-x86_64.tar.zst",
                ),
            ),
        ),
        LinuxDistroFamily(
            distroId = "kali",
            name = "Kali Linux",
            summary = "面向安全审计与网络分析的专用发行版",
            pkgManager = "apt",
            defaultShell = "/bin/bash",
            lxcDistroKey = "kali",
            ociRepo = "kalilinux/kali-rolling",
            versions = listOf(
                LinuxDistroVersion("rolling", "Rolling", "current", "latest", 75),
            ),
        ),
        LinuxDistroFamily(
            distroId = "rockylinux",
            name = "Rocky Linux",
            summary = "企业级 RHEL 兼容发行版，适合生产一致环境",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "rockylinux",
            ociRepo = "rockylinux/rockylinux",
            versions = listOf(
                LinuxDistroVersion("10", "10", "10", "10-minimal", 74),
                LinuxDistroVersion("9", "9", "9", "9-minimal", 70),
                LinuxDistroVersion("8", "8", "8", "8-minimal", 68),
            ),
        ),
        LinuxDistroFamily(
            distroId = "almalinux",
            name = "AlmaLinux",
            summary = "社区维护的 RHEL 长期兼容发行版",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "almalinux",
            ociRepo = "almalinux",
            versions = listOf(
                LinuxDistroVersion("10", "10", "10", "10-minimal", 72),
                LinuxDistroVersion("9", "9", "9", "9-minimal", 68),
                LinuxDistroVersion("8", "8", "8", "8-minimal", 66),
            ),
        ),
        LinuxDistroFamily(
            distroId = "centos",
            name = "CentOS Stream",
            summary = "上游企业级滚动预览发行版",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "centos",
            ociRepo = "quay.io/centos/centos",
            versions = listOf(
                LinuxDistroVersion("10-Stream", "10 Stream", "10-Stream", "stream10", 72),
                LinuxDistroVersion("9-Stream", "9 Stream", "9-Stream", "stream9", 70),
            ),
        ),
        LinuxDistroFamily(
            distroId = "opensuse",
            name = "openSUSE",
            summary = "提供 Tumbleweed 滚动版与多代 Leap 稳定版，采用 Zypper 管理",
            pkgManager = "zypper",
            defaultShell = "/bin/bash",
            lxcDistroKey = "opensuse",
            ociRepo = "opensuse/leap",
            versions = listOf(
                LinuxDistroVersion("tumbleweed", "Tumbleweed", "tumbleweed", "latest", 65),
                LinuxDistroVersion("16.1", "Leap 16.1", "16.1", "16.1", 64),
                LinuxDistroVersion("16.0", "Leap 16.0", "16.0", "16.0", 63),
                LinuxDistroVersion("15.6", "Leap 15.6", "15.6", "15.6", 62),
            ),
        ),
        LinuxDistroFamily(
            distroId = "void",
            name = "Void Linux",
            summary = "精简高速独立发行版，支持 glibc 与 musl 变体及 XBPS 包管理",
            pkgManager = "xbps",
            defaultShell = "/bin/sh",
            lxcDistroKey = "voidlinux",
            ociRepo = "ghcr.io/void-linux/void-glibc",
            versions = listOf(
                LinuxDistroVersion("glibc", "glibc", "current", "latest", 45, isMusl = false, lxcVariant = "default"),
                LinuxDistroVersion("musl", "musl", "current", "latest", 38, isMusl = true, lxcVariant = "musl"),
            ),
        ),
        LinuxDistroFamily(
            distroId = "devuan",
            name = "Devuan",
            summary = "无 systemd 的 Debian 衍生发行版",
            pkgManager = "apt",
            defaultShell = "/bin/bash",
            lxcDistroKey = "devuan",
            ociRepo = "devuan/devuan",
            versions = listOf(
                LinuxDistroVersion("excalibur", "6 Excalibur", "excalibur", "excalibur", 48),
                LinuxDistroVersion("daedalus", "5 Daedalus", "daedalus", "daedalus", 45),
                LinuxDistroVersion("chimaera", "4 Chimaera", "chimaera", "chimaera", 42),
            ),
        ),
        LinuxDistroFamily(
            distroId = "gentoo",
            name = "Gentoo",
            summary = "源码构建与 Portage 定制发行版",
            pkgManager = "emerge",
            defaultShell = "/bin/bash",
            lxcDistroKey = "gentoo",
            ociRepo = "gentoo/stage3",
            versions = listOf(
                LinuxDistroVersion("openrc", "Stage3 OpenRC", "current", "latest", 220, lxcVariant = "openrc"),
                LinuxDistroVersion("systemd", "Stage3 systemd", "current", "systemd", 240, lxcVariant = "systemd"),
            ),
        ),
        LinuxDistroFamily(
            distroId = "oracle",
            name = "Oracle Linux",
            summary = "兼容 RHEL 的企业发行版",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "oracle",
            ociRepo = "oraclelinux",
            versions = listOf(
                LinuxDistroVersion("10", "10", "10", "10-slim", 68),
                LinuxDistroVersion("9", "9", "9", "9-slim", 66),
                LinuxDistroVersion("8", "8", "8", "8-slim", 64),
            ),
        ),
        LinuxDistroFamily(
            distroId = "openeuler",
            name = "openEuler",
            summary = "面向 ARM64 与服务器生态深度优化的企业级发行版",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "openeuler",
            ociRepo = "openeuler/openeuler",
            versions = listOf(
                LinuxDistroVersion("24.03", "24.03 LTS", "24.03", "24.03-lts", 65),
                LinuxDistroVersion("22.03", "22.03 LTS", "22.03", "22.03-lts", 62),
            ),
        ),
        LinuxDistroFamily(
            distroId = "amazonlinux",
            name = "Amazon Linux",
            summary = "面向云原生与服务端构建的轻量 RHEL 系发行版",
            pkgManager = "dnf",
            defaultShell = "/bin/bash",
            caCertPath = "/etc/pki/tls/certs/ca-bundle.crt",
            lxcDistroKey = "amazonlinux",
            ociRepo = "amazonlinux",
            versions = listOf(
                LinuxDistroVersion("2023", "2023", "2023", "2023", 60),
                LinuxDistroVersion("2", "2", "2", "2", 58),
            ),
        ),
        LinuxDistroFamily(
            distroId = "openwrt",
            name = "OpenWrt",
            summary = "极简嵌入式网络发行版，适合路由与网络工具链实验",
            pkgManager = "apk",
            defaultShell = "/bin/ash",
            isMusl = true,
            lxcDistroKey = "openwrt",
            ociRepo = "openwrt/rootfs",
            versions = listOf(
                LinuxDistroVersion("25.12", "25.12", "25.12", "latest", 6, isMusl = true),
                LinuxDistroVersion("snapshot", "Snapshot", "snapshot", "latest", 6, isMusl = true),
            ),
        ),
    )

    /** 兼容既有扁平目录访问：展开全部发行版家族与版本条目。 */
    val PRESETS: List<LinuxDistroPreset> by lazy {
        FAMILIES.flatMap { family ->
            family.versions.map { ver -> resolvePreset(family, ver, "tuna") }
        }
    }

    /** 根据镜像站偏好构造 LXC 目录索引地址。 */
    fun buildLxcIndexUrl(
        lxcDistroKey: String,
        lxcRelease: String,
        arch: String,
        mirrorPreset: String = "tuna",
        lxcVariant: String = "default",
    ): String {
        val base = when (mirrorPreset.lowercase()) {
            "ustc" -> "https://mirrors.ustc.edu.cn/lxc-images/images"
            "official", "aliyun" -> "https://images.linuxcontainers.org/images"
            else -> "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images"
        }
        val cleanArch = if (arch.equals("x86_64", ignoreCase = true) || arch.equals("amd64", ignoreCase = true)) "amd64" else "arm64"
        val variant = lxcVariant.trim().ifBlank { "default" }
        return "$base/$lxcDistroKey/$lxcRelease/$cleanArch/$variant/"
    }

    /** 将发行版家族 + 指定版本或用户自由输入的任意版本号解析为可直接安装的 LinuxDistroPreset。 */
    fun resolvePreset(
        family: LinuxDistroFamily,
        version: LinuxDistroVersion,
        mirrorPreset: String = "tuna",
    ): LinuxDistroPreset {
        val lxcArm = buildLxcIndexUrl(family.lxcDistroKey, version.lxcRelease, "arm64", mirrorPreset, version.lxcVariant)
        val lxcX64 = buildLxcIndexUrl(family.lxcDistroKey, version.lxcRelease, "amd64", mirrorPreset, version.lxcVariant)
        val preferCnMirror = mirrorPreset.equals("tuna", ignoreCase = true) || mirrorPreset.equals("ustc", ignoreCase = true)
        val armUrl = if (preferCnMirror) lxcArm else version.directUrlArm64.ifBlank { lxcArm }
        val x64Url = if (preferCnMirror) lxcX64 else version.directUrlX86_64.ifBlank { lxcX64 }
        val fallbackArm = if (preferCnMirror) version.directUrlArm64 else lxcArm
        val fallbackX64 = if (preferCnMirror) version.directUrlX86_64 else lxcX64

        val ociRef = when {
            family.distroId == "opensuse" && version.version.equals("tumbleweed", ignoreCase = true) ->
                "opensuse/tumbleweed:latest"
            family.distroId == "void" && version.isMusl ->
                "ghcr.io/void-linux/void-musl:latest"
            else -> "${family.ociRepo}:${version.ociTag}"
        }
        val musl = family.isMusl || version.isMusl
        return LinuxDistroPreset(
            id = "${family.distroId}-${version.version}".lowercase(),
            distroId = family.distroId,
            version = version.version,
            label = "${family.name} ${version.label}".trim(),
            summary = family.summary,
            pkgManager = family.pkgManager,
            defaultShell = family.defaultShell,
            isMusl = musl,
            caCertPath = family.caCertPath,
            lxcDistroKey = family.lxcDistroKey,
            lxcRelease = version.lxcRelease,
            lxcVariant = version.lxcVariant,
            defaultOciRef = ociRef,
            rootfsUrlArm64 = armUrl,
            rootfsUrlX86_64 = x64Url,
            fallbackUrlArm64 = fallbackArm,
            fallbackUrlX86_64 = fallbackX64,
            approxSizeMb = version.approxSizeMb,
        )
    }

    /** 支持用户输入该发行版的任意自定义版本号（自动映射常见数字版本号到 LXC 代号，并保留 OCI 自动回退）。 */
    fun resolveCustomVersion(
        family: LinuxDistroFamily,
        rawVersion: String,
        mirrorPreset: String = "tuna",
    ): LinuxDistroPreset {
        val clean = rawVersion.trim().removePrefix("v").removePrefix("V").ifBlank { family.versions.first().version }
        family.versions.firstOrNull {
            it.version.equals(clean, ignoreCase = true) || it.lxcRelease.equals(clean, ignoreCase = true)
        }?.let { return resolvePreset(family, it, mirrorPreset) }

        val mappedRelease = mapVersionToLxcRelease(family.distroId, clean)
        val mappedOciTag = mapVersionToOciTag(family.distroId, clean)
        val defaultVariant = when {
            family.distroId == "void" && clean.contains("musl", ignoreCase = true) -> "musl"
            family.distroId == "gentoo" && clean.contains("systemd", ignoreCase = true) -> "systemd"
            family.distroId == "gentoo" -> "openrc"
            else -> "default"
        }
        val customVer = LinuxDistroVersion(
            version = clean,
            label = clean,
            lxcRelease = mappedRelease,
            ociTag = mappedOciTag,
            approxSizeMb = family.versions.firstOrNull()?.approxSizeMb ?: 50,
            isMusl = family.isMusl || clean.contains("musl", ignoreCase = true),
            lxcVariant = defaultVariant,
        )
        return resolvePreset(family, customVer, mirrorPreset)
    }

    internal fun mapVersionToLxcRelease(distroId: String, raw: String): String {
        val v = raw.trim().lowercase().removePrefix("v")
        return when (distroId.lowercase()) {
            "ubuntu" -> {
                val majorMinor = v.split(".").take(2).joinToString(".")
                when (majorMinor) {
                    "26.10" -> "stonking"
                    "26.04" -> "resolute"
                    "25.10" -> "questing"
                    "25.04" -> "plucky"
                    "24.10" -> "oracular"
                    "24.04" -> "noble"
                    "23.10" -> "mantic"
                    "23.04" -> "lunar"
                    "22.10" -> "kinetic"
                    "22.04" -> "jammy"
                    "20.04" -> "focal"
                    "18.04" -> "bionic"
                    "16.04" -> "xenial"
                    else -> v
                }
            }
            "debian" -> {
                val major = v.substringBefore('.')
                when (major) {
                    "14" -> "forky"
                    "13" -> "trixie"
                    "12" -> "bookworm"
                    "11" -> "bullseye"
                    "10" -> "buster"
                    "9" -> "stretch"
                    else -> v
                }
            }
            "alpine" -> {
                val parts = v.split(".")
                if (parts.size >= 2 && parts[0].all(Char::isDigit) && parts[1].all(Char::isDigit)) "${parts[0]}.${parts[1]}" else v
            }
            "centos" -> when (v) {
                "10", "stream10", "10-stream" -> "10-Stream"
                "9", "stream9", "9-stream" -> "9-Stream"
                "8", "stream8", "8-stream" -> "8-Stream"
                else -> raw.trim()
            }
            else -> v
        }
    }

    internal fun mapVersionToOciTag(distroId: String, raw: String): String {
        val v = raw.trim().lowercase().removePrefix("v")
        return when (distroId.lowercase()) {
            "centos" -> when (v) {
                "10", "10-stream", "stream10" -> "stream10"
                "9", "9-stream", "stream9" -> "stream9"
                "8", "8-stream", "stream8" -> "stream8"
                else -> v
            }
            "openeuler" -> if (v.matches(Regex("^\\d{2}\\.\\d{2}$"))) "$v-lts" else v
            else -> v
        }
    }

    fun findFamily(distroId: String): LinuxDistroFamily? =
        FAMILIES.firstOrNull { it.distroId.equals(distroId, ignoreCase = true) || it.lxcDistroKey.equals(distroId, ignoreCase = true) }

    fun find(idOrDistro: String): LinuxDistroPreset? =
        PRESETS.firstOrNull { it.id.equals(idOrDistro, ignoreCase = true) || it.distroId.equals(idOrDistro, ignoreCase = true) }

    fun pkgManagerFor(distroId: String): String = when (distroId.lowercase()) {
        "alpine", "openwrt" -> "apk"
        "arch", "archlinux" -> "pacman"
        "fedora", "centos", "rocky", "rockylinux", "alma", "almalinux", "rhel", "oracle", "openeuler", "amazonlinux", "amzn" -> "dnf"
        "opensuse", "suse", "opensuse-leap", "opensuse-tumbleweed" -> "zypper"
        "void", "voidlinux" -> "xbps"
        "gentoo" -> "emerge"
        else -> "apt"
    }
}
