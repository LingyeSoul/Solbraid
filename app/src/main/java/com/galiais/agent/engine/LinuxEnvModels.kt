package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal val serviceIdPattern = Regex("^[a-zA-Z0-9_-]{1,64}$")
internal fun requireServiceId(id: String) = id.also { require(serviceIdPattern.matches(it)) { "非法服务 ID" } }

private val SAFE_LINUX_ENV_ID_RE = Regex("^[a-z0-9]{4,12}$")

/** 自定义宿主机 → 容器绑定挂载项。 */
@Immutable
data class LinuxBindMount(
    val id: String = UUID.randomUUID().toString().replace("-", "").take(8),
    val hostPath: String,
    val guestPath: String,
    val readOnly: Boolean = false,
    val enabled: Boolean = true,
    val label: String = "",
    /** "custom" | "sdcard" | "shared" */
    val kind: String = "custom",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("hostPath", hostPath)
        put("guestPath", guestPath)
        put("readOnly", readOnly)
        put("enabled", enabled)
        put("label", label)
        put("kind", kind)
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxBindMount? {
            if (obj == null) return null
            val host = obj.optString("hostPath").trim()
            val guest = obj.optString("guestPath").trim()
            if (host.isEmpty() || guest.isEmpty()) return null
            return LinuxBindMount(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString().replace("-", "").take(8) },
                hostPath = host,
                guestPath = guest,
                readOnly = obj.optBoolean("readOnly", false),
                enabled = obj.optBoolean("enabled", true),
                label = obj.optString("label"),
                kind = obj.optString("kind", "custom"),
            )
        }
    }
}

/** 每 Linux 环境独立网络、代理、DNS、Hosts 与 SSH 入口配置。 */
@Immutable
data class LinuxNetworkConfig(
    /** "host"（继承宿主）| "custom"（独立代理）| "direct"（直连） */
    val proxyMode: String = "host",
    val proxyUrl: String = "",
    val noProxy: String = "127.0.0.1,localhost,::1",
    /** "android"（跟随 Android 实时 DNS）| "custom" */
    val dnsMode: String = "android",
    val dnsServers: List<String> = listOf("223.5.5.5", "1.1.1.1"),
    val hostsEntries: List<String> = emptyList(),
    val hostname: String = "",
    val sshdEnabled: Boolean = false,
    val sshdPort: Int = 2222,
) {
    fun toJson(redactSecrets: Boolean = false): JSONObject = JSONObject().apply {
        put("proxyMode", proxyMode)
        put("proxyUrl", if (redactSecrets) redactUrlCredentials(proxyUrl) else proxyUrl)
        put("noProxy", noProxy)
        put("dnsMode", dnsMode)
        put("dnsServers", JSONArray().apply { dnsServers.forEach { put(it) } })
        put("hostsEntries", JSONArray().apply { hostsEntries.forEach { put(it) } })
        put("hostname", hostname)
        put("sshdEnabled", sshdEnabled)
        put("sshdPort", sshdPort)
    }

    companion object {
        private fun redactUrlCredentials(raw: String): String =
            raw.replace(Regex("^(https?|socks5h?)://[^/@]+@"), "$1://***@")

        fun fromJson(obj: JSONObject?): LinuxNetworkConfig {
            if (obj == null) return LinuxNetworkConfig()
            val dns = buildList {
                val arr = obj.optJSONArray("dnsServers")
                if (arr != null) for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            val hosts = buildList {
                val arr = obj.optJSONArray("hostsEntries")
                if (arr != null) for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            return LinuxNetworkConfig(
                proxyMode = obj.optString("proxyMode", "host").takeIf { it in setOf("host", "custom", "direct") } ?: "host",
                proxyUrl = obj.optString("proxyUrl").trim(),
                noProxy = obj.optString("noProxy", "127.0.0.1,localhost,::1").trim(),
                dnsMode = obj.optString("dnsMode", "android").takeIf { it in setOf("android", "custom") } ?: "android",
                dnsServers = dns.ifEmpty { listOf("223.5.5.5", "1.1.1.1") },
                hostsEntries = hosts,
                hostname = obj.optString("hostname").trim().take(63),
                sshdEnabled = obj.optBoolean("sshdEnabled", false),
                sshdPort = obj.optInt("sshdPort", 2222).coerceIn(1024, 65535),
            )
        }
    }
}

/** Root chroot 硬件与设备节点透传白名单。 */
@Immutable
data class LinuxDevicePassthrough(
    val usb: Boolean = false,
    val gpu: Boolean = false,
    val tun: Boolean = false,
    val kvm: Boolean = false,
    /** "ro" | "rw" | "off" */
    val sysMountMode: String = "ro",
    val customDevNodes: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("usb", usb)
        put("gpu", gpu)
        put("tun", tun)
        put("kvm", kvm)
        put("sysMountMode", sysMountMode)
        put("customDevNodes", JSONArray().apply { customDevNodes.forEach { put(it) } })
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxDevicePassthrough {
            if (obj == null) return LinuxDevicePassthrough()
            val nodes = buildList {
                val arr = obj.optJSONArray("customDevNodes")
                if (arr != null) for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.startsWith("/dev/") }?.let(::add)
            }
            return LinuxDevicePassthrough(
                usb = obj.optBoolean("usb", false),
                gpu = obj.optBoolean("gpu", false),
                tun = obj.optBoolean("tun", false),
                kvm = obj.optBoolean("kvm", false),
                sysMountMode = obj.optString("sysMountMode", "ro").takeIf { it in setOf("ro", "rw", "off") } ?: "ro",
                customDevNodes = nodes,
            )
        }
    }
}

internal val linuxLoginName = Regex("[a-z_][a-z0-9_-]{0,31}")
internal const val linuxLoginHint = "登录名须以小写字母或下划线开头，仅可包含小写字母、数字、下划线和连字符，最多 32 位"

internal fun requireLinuxLogin(value: String): String {
    require(linuxLoginName.matches(value)) { linuxLoginHint }
    return value
}

/** 用户身份、Shell 与 Root chroot / PRoot 底层运行参数微调。 */
@Immutable
data class LinuxRuntimeTuning(
    val defaultUser: String = "agent",
    val uid: Int = 1000,
    val loginShell: String = "",
    val sudoNoPasswd: Boolean = true,
    // Root chroot 专属
    val shmSizeMb: Int = 64,
    val hidePid: Boolean = true,
    val oomScoreAdj: Int = -500,
    val cpuQuotaPercent: Int = 0, // 0 = 不限制
    val cpuSet: String = "",
    val memoryMaxMb: Int = 0, // 0 = 不限制
    val ulimitNoFile: Int = 65536,
    val ulimitNproc: Int = 4096,
    val mountNoExec: Boolean = false,
    val mountNoSuid: Boolean = false,
    val mountNoDev: Boolean = false,
    // PRoot 专属
    val prootFakeRoot: Boolean = false,
    val prootLink2Symlink: Boolean = true,
    val prootKernelRelease: String = "",
    val prootKillOnExit: Boolean = true,
    val prootNoSeccomp: Boolean = false,
    val prootExtraArgs: List<String> = emptyList(),
    val envPassthroughWhitelist: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("defaultUser", requireLinuxLogin(defaultUser))
        put("uid", uid)
        put("loginShell", loginShell)
        put("sudoNoPasswd", sudoNoPasswd)
        put("shmSizeMb", shmSizeMb)
        put("hidePid", hidePid)
        put("oomScoreAdj", oomScoreAdj)
        put("cpuQuotaPercent", cpuQuotaPercent)
        put("cpuSet", cpuSet)
        put("memoryMaxMb", memoryMaxMb)
        put("ulimitNoFile", ulimitNoFile)
        put("ulimitNproc", ulimitNproc)
        put("mountNoExec", mountNoExec)
        put("mountNoSuid", mountNoSuid)
        put("mountNoDev", mountNoDev)
        put("prootFakeRoot", prootFakeRoot)
        put("prootLink2Symlink", prootLink2Symlink)
        put("prootKernelRelease", prootKernelRelease)
        put("prootKillOnExit", prootKillOnExit)
        put("prootNoSeccomp", prootNoSeccomp)
        put("prootExtraArgs", JSONArray().apply { prootExtraArgs.forEach { put(it) } })
        put("envPassthroughWhitelist", JSONArray().apply { envPassthroughWhitelist.forEach { put(it) } })
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxRuntimeTuning {
            if (obj == null) return LinuxRuntimeTuning()
            fun strList(key: String) = buildList {
                val arr = obj.optJSONArray(key)
                if (arr != null) for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            return LinuxRuntimeTuning(
                defaultUser = obj.optString("defaultUser", "agent").takeIf(linuxLoginName::matches) ?: "agent",
                uid = obj.optInt("uid", 1000).coerceIn(0, 65534),
                loginShell = obj.optString("loginShell").trim(),
                sudoNoPasswd = obj.optBoolean("sudoNoPasswd", true),
                shmSizeMb = obj.optInt("shmSizeMb", 64).coerceIn(16, 4096),
                hidePid = obj.optBoolean("hidePid", true),
                oomScoreAdj = obj.optInt("oomScoreAdj", -500).coerceIn(-1000, 1000),
                cpuQuotaPercent = obj.optInt("cpuQuotaPercent", 0).coerceIn(0, 1600),
                cpuSet = obj.optString("cpuSet").trim().take(32),
                memoryMaxMb = obj.optInt("memoryMaxMb", 0).coerceIn(0, 65536),
                ulimitNoFile = obj.optInt("ulimitNoFile", 65536).coerceIn(1024, 1048576),
                ulimitNproc = obj.optInt("ulimitNproc", 4096).coerceIn(256, 131072),
                mountNoExec = obj.optBoolean("mountNoExec", false),
                mountNoSuid = obj.optBoolean("mountNoSuid", false),
                mountNoDev = obj.optBoolean("mountNoDev", false),
                prootFakeRoot = obj.optBoolean("prootFakeRoot", false),
                prootLink2Symlink = obj.optBoolean("prootLink2Symlink", true),
                prootKernelRelease = obj.optString("prootKernelRelease").trim().take(64),
                prootKillOnExit = obj.optBoolean("prootKillOnExit", true),
                prootNoSeccomp = obj.optBoolean("prootNoSeccomp", false),
                prootExtraArgs = strList("prootExtraArgs"),
                envPassthroughWhitelist = strList("envPassthroughWhitelist"),
            )
        }
    }
}

/** 容器内托管轻量后台服务（如 sshd / redis / postgres / code-server）。 */
@Immutable
data class LinuxManagedService(
    val id: String = UUID.randomUUID().toString().replace("-", "").take(8),
    val name: String,
    val command: String,
    val cwd: String = "/home/agent",
    val autoStart: Boolean = false,
    val runAsRoot: Boolean = false,
) {
    init { requireServiceId(id) }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("command", command)
        put("cwd", cwd)
        put("autoStart", autoStart)
        put("runAsRoot", runAsRoot)
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxManagedService? {
            if (obj == null) return null
            val name = obj.optString("name").trim()
            val cmd = obj.optString("command").trim()
            if (name.isEmpty() || cmd.isEmpty()) return null
            val id = if (obj.has("id")) obj.opt("id") as? String ?: return null else UUID.randomUUID().toString()
            if (!serviceIdPattern.matches(id)) return null
            return LinuxManagedService(
                id = id,
                name = name.take(48),
                command = cmd.take(1024),
                cwd = obj.optString("cwd", "/home/agent").ifBlank { "/home/agent" },
                autoStart = obj.optBoolean("autoStart", false),
                runAsRoot = obj.optBoolean("runAsRoot", false),
            )
        }
    }
}

/** 发行版运维：换源、独立环境变量、启动前后 Hook 与托管服务。 */
@Immutable
data class LinuxDistroOpsConfig(
    /** "official" | "tuna" | "ustc" | "aliyun" | "custom" */
    val mirrorPreset: String = "tuna",
    val customMirrorUrl: String = "",
    val envVars: Map<String, String> = emptyMap(),
    val preStartHook: String = "",
    val postStartHook: String = "",
    val services: List<LinuxManagedService> = emptyList(),
) {
    fun toJson(redactSecrets: Boolean = false): JSONObject = JSONObject().apply {
        put("mirrorPreset", mirrorPreset)
        put("customMirrorUrl", customMirrorUrl)
        put("envVars", JSONObject().apply {
            envVars.forEach { (k, v) ->
                val isSensitive = Regex("(?i)(token|secret|password|passwd|api_key|private_key|auth)").containsMatchIn(k)
                if (!redactSecrets || !isSensitive) put(k, v)
            }
        })
        put("preStartHook", preStartHook)
        put("postStartHook", postStartHook)
        put("services", JSONArray().apply { services.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxDistroOpsConfig {
            if (obj == null) return LinuxDistroOpsConfig()
            val envMap = linkedMapOf<String, String>()
            obj.optJSONObject("envVars")?.let { eo ->
                eo.keys().forEach { k -> envMap[k] = eo.optString(k) }
            }
            val svcs = buildList {
                val arr = obj.optJSONArray("services")
                if (arr != null) for (i in 0 until arr.length()) LinuxManagedService.fromJson(arr.optJSONObject(i))?.let(::add)
            }
            return LinuxDistroOpsConfig(
                mirrorPreset = obj.optString("mirrorPreset", "tuna").takeIf { it in setOf("official", "tuna", "ustc", "aliyun", "custom") } ?: "tuna",
                customMirrorUrl = obj.optString("customMirrorUrl").trim(),
                envVars = envMap,
                preStartHook = obj.optString("preStartHook").take(8192),
                postStartHook = obj.optString("postStartHook").take(8192),
                services = svcs,
            )
        }
    }
}

/** 定时快照与自动备份策略。 */
@Immutable
data class LinuxBackupPolicy(
    val enabled: Boolean = false,
    val intervalHours: Int = 24,
    val maxKeep: Int = 3,
    val chargingOnly: Boolean = true,
    val wifiOnly: Boolean = false,
    val includeWorkspace: Boolean = true,
    val includeCache: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("intervalHours", intervalHours)
        put("maxKeep", maxKeep)
        put("chargingOnly", chargingOnly)
        put("wifiOnly", wifiOnly)
        put("includeWorkspace", includeWorkspace)
        put("includeCache", includeCache)
    }

    companion object {
        fun fromJson(obj: JSONObject?): LinuxBackupPolicy {
            if (obj == null) return LinuxBackupPolicy()
            return LinuxBackupPolicy(
                enabled = obj.optBoolean("enabled", false),
                intervalHours = obj.optInt("intervalHours", 24).coerceIn(1, 720),
                maxKeep = obj.optInt("maxKeep", 3).coerceIn(1, 20),
                chargingOnly = obj.optBoolean("chargingOnly", true),
                wifiOnly = obj.optBoolean("wifiOnly", false),
                includeWorkspace = obj.optBoolean("includeWorkspace", true),
                includeCache = obj.optBoolean("includeCache", false),
            )
        }
    }
}

/**
 * 一等公民：独立多 Linux 发行版环境完整配置模型。
 * 短 ID 约束（"default" 或 4-12 位小写字母数字）确保 Android 侧 Unix socket 路径严格小于 108 字节上限。
 */
@Immutable
data class LinuxEnvConfig(
    val id: String,
    val name: String,
    /** "ubuntu" | "debian" | "alpine" | "arch" | "fedora" | "kali" | "void" | "opensuse" | "custom" */
    val distroId: String = "ubuntu",
    val distroVersion: String = "24.04",
    val distroLabel: String = "Ubuntu 24.04",
    val arch: String = "arm64",
    /** "root" | "proot" */
    val backend: String = RUNTIME_MODE_ROOT,
    /** "builtin" | "oci" | "tar" | "clone" */
    val sourceKind: String = "builtin",
    val sourceRef: String = "",
    val isDefault: Boolean = false,
    val isMusl: Boolean = false,
    val idleSleepMinutes: Int = 30,
    val autoStart: Boolean = false,
    val mounts: List<LinuxBindMount> = emptyList(),
    val network: LinuxNetworkConfig = LinuxNetworkConfig(),
    val devices: LinuxDevicePassthrough = LinuxDevicePassthrough(),
    val tuning: LinuxRuntimeTuning = LinuxRuntimeTuning(),
    val distroOps: LinuxDistroOpsConfig = LinuxDistroOpsConfig(),
    val backup: LinuxBackupPolicy = LinuxBackupPolicy(),
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isPrimaryDefault: Boolean get() = id == DEFAULT_LINUX_ENV_ID

    fun normalized(): LinuxEnvConfig {
        requireLinuxLogin(tuning.defaultUser)
        val cleanId = sanitizeEnvId(id)
        val cleanDistro = distroId.trim().lowercase().ifEmpty { "ubuntu" }
        val musl = isMusl || cleanDistro == "alpine"
        return copy(
            id = cleanId,
            name = name.trim().ifEmpty { distroLabel.ifBlank { "Linux 环境" } }.take(48),
            distroId = cleanDistro,
            distroVersion = distroVersion.trim().take(32),
            distroLabel = distroLabel.trim().ifEmpty { "$cleanDistro $distroVersion".trim() }.take(64),
            backend = if (backend == RUNTIME_MODE_PROOT) RUNTIME_MODE_PROOT else RUNTIME_MODE_ROOT,
            sourceKind = sourceKind.takeIf { it in setOf("builtin", "oci", "tar", "clone") } ?: "builtin",
            isMusl = musl,
            idleSleepMinutes = idleSleepMinutes.coerceIn(0, 1440),
        )
    }

    fun toJson(redactSecrets: Boolean = false): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("distroId", distroId)
        put("distroVersion", distroVersion)
        put("distroLabel", distroLabel)
        put("arch", arch)
        put("backend", backend)
        put("sourceKind", sourceKind)
        put("sourceRef", sourceRef)
        put("isDefault", isDefault)
        put("isMusl", isMusl)
        put("idleSleepMinutes", idleSleepMinutes)
        put("autoStart", autoStart)
        put("mounts", JSONArray().apply { mounts.forEach { put(it.toJson()) } })
        put("network", network.toJson(redactSecrets))
        put("devices", devices.toJson())
        put("tuning", tuning.toJson())
        put("distroOps", distroOps.toJson(redactSecrets))
        put("backup", backup.toJson())
        put("createdAt", createdAt)
    }

    /** 导出不含任何敏感凭据的可复现环境配方 JSON，供分享或一键重建同款发行版环境。 */
    fun toRecipeJson(): String = JSONObject().apply {
        put("schema", "solbraid.linux.recipe.v1")
        put("env", toJson(redactSecrets = true).apply {
            remove("id")
            remove("createdAt")
            put("isDefault", false)
        })
    }.toString(2)

    companion object {
        fun newShortEnvId(): String = "lx" + UUID.randomUUID().toString().replace("-", "").take(6)

        fun sanitizeEnvId(raw: String): String {
            val s = raw.trim().lowercase()
            if (s == DEFAULT_LINUX_ENV_ID) return DEFAULT_LINUX_ENV_ID
            val clean = s.replace(Regex("[^a-z0-9]"), "").take(10)
            return if (SAFE_LINUX_ENV_ID_RE.matches(clean)) clean else newShortEnvId()
        }

        fun defaultPrimary(backend: String = RUNTIME_MODE_ROOT): LinuxEnvConfig = LinuxEnvConfig(
            id = DEFAULT_LINUX_ENV_ID,
            name = "默认主环境",
            distroId = "ubuntu",
            distroVersion = "24.04",
            distroLabel = "Ubuntu 24.04 LTS",
            backend = backend,
            sourceKind = "builtin",
            isDefault = true,
            autoStart = true,
            idleSleepMinutes = 0,
        )

        fun fromJson(obj: JSONObject?): LinuxEnvConfig? {
            if (obj == null) return null
            val mounts = buildList {
                val arr = obj.optJSONArray("mounts")
                if (arr != null) for (i in 0 until arr.length()) LinuxBindMount.fromJson(arr.optJSONObject(i))?.let(::add)
            }
            return LinuxEnvConfig(
                id = obj.optString("id").ifBlank { newShortEnvId() },
                name = obj.optString("name"),
                distroId = obj.optString("distroId", "ubuntu"),
                distroVersion = obj.optString("distroVersion", "24.04"),
                distroLabel = obj.optString("distroLabel", "Ubuntu 24.04"),
                arch = obj.optString("arch", "arm64"),
                backend = obj.optString("backend", RUNTIME_MODE_ROOT),
                sourceKind = obj.optString("sourceKind", "builtin"),
                sourceRef = obj.optString("sourceRef"),
                isDefault = obj.optBoolean("isDefault", false),
                isMusl = obj.optBoolean("isMusl", false),
                idleSleepMinutes = obj.optInt("idleSleepMinutes", 30),
                autoStart = obj.optBoolean("autoStart", false),
                mounts = mounts,
                network = LinuxNetworkConfig.fromJson(obj.optJSONObject("network")),
                devices = LinuxDevicePassthrough.fromJson(obj.optJSONObject("devices")),
                tuning = LinuxRuntimeTuning.fromJson(obj.optJSONObject("tuning")),
                distroOps = LinuxDistroOpsConfig.fromJson(obj.optJSONObject("distroOps")),
                backup = LinuxBackupPolicy.fromJson(obj.optJSONObject("backup")),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            ).normalized()
        }

        fun fromRecipeJson(raw: String): LinuxEnvConfig {
            val root = JSONObject(raw.trim())
            val envObj = root.optJSONObject("env") ?: root
            val parsed = fromJson(envObj) ?: error("无效的 Linux 环境配方 JSON")
            return parsed.copy(id = newShortEnvId(), isDefault = false, createdAt = System.currentTimeMillis())
        }
    }
}

/** 单个 Linux 环境的实时运行状态快照。 */
@Immutable
data class LinuxEnvRuntimeState(
    val envId: String,
    /** "stopped" | "starting" | "running" | "sleeping" | "installing" | "error" */
    val phase: String = "stopped",
    val installed: Boolean = false,
    val diskBytes: Long = 0L,
    val cacheBytes: Long = 0L,
    val workspaceBytes: Long = 0L,
    val activeProcesses: Int = 0,
    val activePorts: List<Int> = emptyList(),
    val lastError: String = "",
    val progressMessage: String = "",
)
