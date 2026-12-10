package com.galiais.agent

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** 按运行模式保存成功握手的组件版本，不回滚用户工作区和配置。 */
internal class RuntimeCheckpoint(private val context: Context, private val mode: String) {
    companion object {
        fun activeNativeDirectory(context: Context, mode: String): File {
            val installed = File(context.applicationInfo.nativeLibraryDir)
            val marker = AtomicFile(File(context.noBackupFilesDir, "runtime-native-$mode.path"))
            if (!marker.baseFile.exists()) return installed
            val value = marker.openRead().bufferedReader().use { it.readText() }.trim()
            if (value == "installed") return installed
            val selected = File(value).canonicalFile
            val checkpointRoot = File(context.noBackupFilesDir, "runtime-checkpoint-$mode").canonicalFile
            check(selected == installed.canonicalFile ||
                (selected.parentFile == checkpointRoot && selected.name.matches(Regex("native-[0-9a-f]{64}")))) { "运行组件路径无效" }
            check(selected.isDirectory) { "所选运行组件不存在，请重新启动运行环境" }
            return selected
        }
    }
    private val prefix = "galiais/runtime"
    private val directory = File(context.noBackupFilesDir, "runtime-checkpoint-$mode")
    private val prefs = context.getSharedPreferences("runtime-checkpoint-$mode", Context.MODE_PRIVATE)
    private val manifestName = "package-manifest.json"
    private val candidate by lazy { ZipFile(context.applicationInfo.sourceDir).use(::packageIdentity) }
    private val healthy get() = prefs.getString("healthy", null)
    val changed get() = healthy != null && healthy != candidate
    val useBaseline get() = changed && prefs.getString("rejected", null) == candidate

    fun selectInstalledNative() = selectNative(File(context.applicationInfo.nativeLibraryDir))

    private fun selectNative(native: File) {
        val marker = AtomicFile(File(context.noBackupFilesDir, "runtime-native-$mode.path"))
        val output = marker.startWrite()
        try {
            val value = if (native.canonicalFile == File(context.applicationInfo.nativeLibraryDir).canonicalFile) "installed" else native.canonicalPath
            output.write(value.toByteArray(Charsets.UTF_8))
            marker.finishWrite(output)
        } catch (error: Exception) {
            marker.failWrite(output)
            throw error
        }
    }

    private fun packageIdentity(zip: ZipFile): String {
        val manifest = requireNotNull(zip.getEntry("assets/$prefix/$manifestName"))
        val native = zip.entries().asSequence().filter { it.name.startsWith("lib/") && !it.isDirectory }
            .sortedBy { it.name }.joinToString("\n") { "${it.name}:${it.size}:${it.crc}" }
        val signature = digest(zip.getInputStream(manifest)) + "\n" + native
        return hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray(Charsets.UTF_8)))
    }

    fun markReady(recovered: Boolean) {
        if (recovered) {
            check(prefs.edit().putString("rejected", candidate).commit()) { "无法保存安全模式状态" }
            return
        }
        val old = healthy
        val baseline = archive(candidate)
        if (old == candidate && baseline.baseFile.isFile) return
        val output = baseline.startWrite()
        val archiveHash = MessageDigest.getInstance("SHA-256")
        try {
            java.security.DigestInputStream(File(context.applicationInfo.sourceDir).inputStream(), archiveHash).use { it.copyTo(output, 262144) }
            baseline.finishWrite(output)
        } catch (error: Exception) {
            baseline.failWrite(output)
            throw error
        }
        check(prefs.edit().putString("healthy", candidate).putString("archiveSha256", hex(archiveHash.digest())).remove("rejected").commit()) { "无法保存已验证的运行版本" }
        if (old != null && old != candidate) {
            archive(old).delete()
            val obsolete = File(directory, "native-$old")
            if (obsolete.isDirectory && !java.nio.file.Files.isSymbolicLink(obsolete.toPath())) {
                // 只清理本组件生成的平铺目录，不递归进入意外内容。
                obsolete.listFiles()?.filter { !it.isDirectory || java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    ?.forEach { check(it.delete()) { "无法清理旧组件：${it.name}" } }
                check(obsolete.delete()) { "无法清理旧组件目录" }
            }
        }
    }

    private fun archive(id: String): AtomicFile {
        require(id.matches(Regex("[0-9a-f]{64}")))
        return AtomicFile(File(directory, "$id.apk"))
    }

    fun restore(directory: File, cancelled: () -> Boolean) {
        val baseline = archive(requireNotNull(healthy))
        baseline.openRead().close()
        prefs.getString("archiveSha256", null)?.let { expected ->
            check(digest(baseline.openRead()) == expected) { "安全模式安装包校验失败" }
        }
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val saved = pm.getPackageArchiveInfo(baseline.baseFile.path, flags)
        val installed = pm.getPackageInfo(context.packageName, flags)
        val signers = installed.signingInfo?.apkContentsSigners?.toSet()
        check(!signers.isNullOrEmpty() && saved?.packageName == context.packageName &&
            saved.signingInfo?.apkContentsSigners?.toSet() == signers) { "安全模式安装包签名不匹配" }
        ZipFile(baseline.baseFile).use { zip ->
            val manifest = requireNotNull(zip.getEntry("assets/$prefix/$manifestName"))
            check(packageIdentity(zip) == healthy || digest(zip.getInputStream(manifest)) == healthy) { "安全模式组件清单校验失败" }
            val files = JSONObject(zip.getInputStream(manifest).bufferedReader().use { it.readText() }).getJSONArray("files")
            for (i in 0 until files.length()) {
                check(!cancelled()) { "已取消恢复" }
                val spec = files.getJSONObject(i)
                val name = spec.getString("name")
                require(name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")))
                val entry = requireNotNull(zip.getEntry("assets/$prefix/$name")) { "安全模式缺少组件：$name" }
                val target = AtomicFile(File(directory, name))
                val output = target.startWrite()
                try {
                    val hash = MessageDigest.getInstance("SHA-256")
                    val count = java.security.DigestInputStream(zip.getInputStream(entry), hash).use { it.copyTo(output) }
                    check(count == spec.getLong("size") && hex(hash.digest()) == spec.getString("sha256")) { "安全模式组件校验失败：$name" }
                    target.finishWrite(output)
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
            val target = AtomicFile(File(directory, manifestName))
            val output = target.startWrite()
            try {
                zip.getInputStream(manifest).use { it.copyTo(output) }
                target.finishWrite(output)
            } catch (error: Exception) {
                target.failWrite(output)
                throw error
            }
            val abi = Build.SUPPORTED_ABIS.firstOrNull { zip.getEntry("lib/$it/libbin_node.so") != null }
                ?: error("安全模式缺少当前设备的原生组件")
            val native = File(this.directory, "native-$healthy").apply {
                check(isDirectory || mkdirs())
                check(setReadable(true, false) && setExecutable(true, false)) { "无法设置安全模式组件目录权限" }
            }
            val installed = File(context.applicationInfo.nativeLibraryDir)
            val entries = zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("lib/$abi/") }.toList()
            check(entries.any { it.name.endsWith("/libbin_codex.so") } && entries.any { it.name.endsWith("/libbin_node.so") }) { "安全模式原生组件不完整" }
            for (entry in entries) {
                check(!cancelled()) { "已取消恢复" }
                val name = entry.name.removePrefix("lib/$abi/")
                require(name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*\\.so")))
                val file = File(native, name)
                // PRoot 的 Android 启动器必须来自系统安装目录；客户机 CLI 与资源使用基线版本。
                val hostLibrary = mode == "proot" && (!name.startsWith("libbin_") && !name.startsWith("libpayload_") || name == "libbin_qemu_x86_64.so")
                if (hostLibrary || name == "libpayload_rootfs.so") {
                    val source = File(installed, name)
                    check(source.isFile) { "安装包缺少平台组件：$name" }
                    if (java.nio.file.Files.isSymbolicLink(file.toPath()) || file.exists()) check(file.delete())
                    Os.symlink(source.absolutePath, file.absolutePath)
                    continue
                }
                if (java.nio.file.Files.isSymbolicLink(file.toPath())) check(file.delete())
                val target = AtomicFile(file)
                val output = target.startWrite()
                try {
                    val crc = java.util.zip.CRC32()
                    val count = java.util.zip.CheckedInputStream(zip.getInputStream(entry), crc).use { it.copyTo(output, 262144) }
                    check(count == entry.size && crc.value == entry.crc) { "安全模式原生组件校验失败：$name" }
                    target.finishWrite(output)
                    check(file.setReadable(true, false) && file.setExecutable(true, false)) { "无法设置组件执行权限：$name" }
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
            selectNative(native)
        }
    }

    private fun digest(input: InputStream): String = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        hex(hash.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
