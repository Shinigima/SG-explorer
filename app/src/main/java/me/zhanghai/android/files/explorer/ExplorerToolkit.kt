package me.zhanghai.android.files.explorer

import android.content.Context
import android.content.pm.PackageInstaller
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * SG Explorer's reusable file-operation layer.
 *
 * UI screens should call these functions from a worker dispatcher and present progress/errors.
 * File paths must come from user-authorized storage locations.
 */
object ExplorerToolkit {
    data class DuplicateGroup(val sha256: String, val files: List<File>, val bytes: Long)
    data class RenameResult(val renamed: List<Pair<File, File>>, val failures: List<Pair<File, String>>)
    data class PaneState(val left: String, val right: String, val activePane: Pane = Pane.LEFT)
    enum class Pane { LEFT, RIGHT }

    fun findDuplicates(roots: List<File>, onProgress: (Long) -> Unit = {}): List<DuplicateGroup> {
        val candidates = roots.flatMap { root ->
            if (root.isDirectory) root.walkTopDown().filter { it.isFile }.toList()
            else listOf(root).filter { it.isFile }
        }
        val bySize = candidates.groupBy { it.length() }.filterKeys { it > 0L }
        val byHash = linkedMapOf<String, MutableList<File>>()
        var done = 0L
        bySize.values.flatten().forEach { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(FileInputStream(file)).use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            byHash.getOrPut(hash) { mutableListOf() }.add(file)
            done += file.length()
            onProgress(done)
        }
        return byHash.mapNotNull { (hash, files) ->
            if (files.size < 2) null else DuplicateGroup(hash, files, files.first().length())
        }.sortedByDescending { it.bytes }
    }

    /**
     * Template tokens: {name}, {ext}, {index}. Regex replacement is optional.
     * All target names are validated before the first rename; existing files are never overwritten.
     */
    fun batchRename(
        files: List<File>,
        template: String,
        startIndex: Int = 1,
        regexPattern: String? = null,
        regexReplacement: String = ""
    ): RenameResult {
        require(files.distinct().size == files.size) { "Duplicate input files" }
        val plans = files.mapIndexed { offset, file ->
            require(file.exists()) { "Missing file: ${file.name}" }
            val ext = file.extension
            val stem = if (ext.isEmpty()) file.name else file.name.removeSuffix(".$ext")
            var base = template.replace("{name}", stem)
                .replace("{ext}", ext)
                .replace("{index}", (startIndex + offset).toString())
            if (regexPattern != null) base = Regex(regexPattern).replace(base, regexReplacement)
            val name = if (ext.isNotEmpty() && !base.endsWith(".$ext")) "$base.$ext" else base
            require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\'))
            file to File(file.parentFile, name)
        }
        val targets = plans.map { it.second.canonicalPath }
        require(targets.distinct().size == targets.size) { "Two files would have the same destination" }
        plans.forEach { (source, target) ->
            require(!target.exists() || target.canonicalFile == source.canonicalFile) {
                "Destination already exists: ${target.name}"
            }
        }
        val staged = mutableListOf<Pair<File, File>>()
        try {
            plans.forEachIndexed { index, (source, target) ->
                val temp = File(source.parentFile, ".sgx-rename-${System.nanoTime()}-$index")
                check(source.renameTo(temp)) { "Could not stage ${source.name}" }
                staged += temp to target
            }
            val completed = mutableListOf<Pair<File, File>>()
            staged.forEach { (temp, target) ->
                check(temp.renameTo(target)) { "Could not rename to ${target.name}" }
                completed += temp to target
            }
            return RenameResult(completed.map { (temp, target) ->
                val original = plans[completed.indexOf(temp to target)].first
                original to target
            }, emptyList())
        } catch (error: Exception) {
            staged.forEach { (temp, target) ->
                if (temp.exists()) {
                    val original = plans.firstOrNull { it.second == target }?.first
                    if (original != null) temp.renameTo(original)
                } else if (target.exists()) {
                    val original = plans.firstOrNull { it.second == target }?.first
                    if (original != null) target.renameTo(original)
                }
            }
            throw error
        }
    }

    fun readHex(file: File, offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length in 0..(1024 * 1024))
        RandomAccessFile(file, "r").use { raf ->
            if (offset >= raf.length()) return ByteArray(0)
            raf.seek(offset)
            val result = ByteArray(minOf(length.toLong(), raf.length() - offset).toInt())
            raf.readFully(result)
            return result
        }
    }

    fun writeHex(file: File, offset: Long, bytes: ByteArray) {
        require(offset >= 0 && bytes.size <= 1024 * 1024)
        RandomAccessFile(file, "rw").use { raf ->
            require(offset <= raf.length()) { "Hex writes cannot create sparse gaps" }
            raf.seek(offset)
            raf.write(bytes)
            raf.fd.sync()
        }
    }

    fun createZip(output: File, inputs: List<File>) {
        require(inputs.isNotEmpty())
        ZipOutputStream(BufferedOutputStream(FileOutputStream(output))).use { zip ->
            inputs.forEach { input ->
                require(input.exists())
                val base = input.parentFile ?: input
                val files = if (input.isDirectory) input.walkTopDown().filter { it.isFile }.toList()
                    else listOf(input)
                files.forEach { file ->
                    val entryName = if (input.isDirectory) {
                        input.name + "/" + file.relativeTo(input).invariantSeparatorsPath
                    } else file.name
                    zip.putNextEntry(ZipEntry(entryName))
                    file.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    /** Extracts ZIP/XAPK containers while rejecting path traversal and symlink-style escapes. */
    fun extractContainer(input: File, destination: File, onEntry: (String) -> Unit = {}) {
        val root = destination.canonicalFile
        require(root.exists() || root.mkdirs()) { "Cannot create destination" }
        ZipInputStream(BufferedInputStream(FileInputStream(input))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = File(root, entry.name).canonicalFile
                require(target.path == root.path || target.path.startsWith(root.path + File.separator)) {
                    "Unsafe archive path: ${entry.name}"
                }
                if (entry.isDirectory) {
                    check(target.isDirectory || target.mkdirs()) { "Cannot create directory" }
                } else {
                    target.parentFile?.let { check(it.isDirectory || it.mkdirs()) }
                    BufferedOutputStream(FileOutputStream(target)).use { zip.copyTo(it) }
                }
                onEntry(entry.name)
                zip.closeEntry()
            }
        }
    }

    /**
     * Installs APK splits through Android's user-confirmed PackageInstaller flow.
     * The system still displays its install confirmation; this does not bypass Android security.
     */
    fun installApkSplits(context: Context, apkFiles: List<File>): Int {
        require(apkFiles.isNotEmpty() && apkFiles.all { it.isFile && it.extension.equals("apk", true) })
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                apkFiles.forEachIndexed { index, file ->
                    session.openWrite("split-$index.apk", 0, file.length()).use { output ->
                        file.inputStream().use { it.copyTo(output) }
                        session.fsync(output)
                    }
                }
                // Caller must attach a PendingIntent callback and commit via a user-visible flow.
                // Return the prepared session ID so the UI can own that confirmation lifecycle.
            }
            return sessionId
        } catch (error: Exception) {
            installer.abandonSession(sessionId)
            throw error
        }
    }

    /**
     * Minimal token-gated LAN download server. It serves only explicitly supplied files,
     * listens on the requested interface/port, and stops when close() is called.
     */
    class LanShareServer(
        private val files: List<File>,
        private val token: String,
        port: Int = 0
    ) : AutoCloseable {
        private val server = ServerSocket(port)
        @Volatile private var running = true
        val port: Int get() = server.localPort

        init {
            require(token.length >= 24) { "Use a random token of at least 24 characters" }
            require(files.all { it.isFile })
        }

        fun serve() {
            while (running) {
                val socket = try { server.accept() } catch (_: Exception) { if (!running) break else continue }
                Thread { handle(socket) }.start()
            }
        }

        private fun handle(socket: Socket) {
            socket.use { client ->
                client.soTimeout = 5000
                val reader = client.getInputStream().bufferedReader()
                val request = reader.readLine() ?: return
                val parts = request.split(' ')
                val path = parts.getOrNull(1) ?: "/"
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val index = line.indexOf(':')
                    if (index > 0) headers[line.substring(0, index).trim().lowercase(Locale.ROOT)] =
                        line.substring(index + 1).trim()
                }
                val output = BufferedOutputStream(client.getOutputStream())
                if (headers["authorization"] != "Bearer $token" || parts.firstOrNull() != "GET") {
                    output.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    return
                }
                val index = path.removePrefix("/").toIntOrNull()
                val file = index?.let { files.getOrNull(it) }
                if (file == null) {
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                } else {
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: ${file.length()}\r\nContent-Disposition: attachment; filename=\"${file.name.replace("\"", "")}\"\r\nConnection: close\r\n\r\n".toByteArray())
                    file.inputStream().use { it.copyTo(output) }
                }
                output.flush()
            }
        }

        override fun close() {
            running = false
            server.close()
        }
    }
}
