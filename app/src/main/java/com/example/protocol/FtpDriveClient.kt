package com.example.protocol

import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Pure-Kotlin RFC-959 FTP client with passive mode (PASV), binary streaming (TYPE I),
 * Unix LIST parser, and full file/directory operations. Zero extra dependencies.
 */
class FtpDriveClient(
    private val drive: DriveEntity,
    private val password: String
) : DriveClient {

    override val supportsWrite: Boolean get() = !drive.readOnly

    private val cleanHost: String
        get() = drive.hostUrl.trim()
            .removePrefix("ftp://")
            .removePrefix("ftps://")
            .substringBefore('/')
            .substringBefore(':')

    private val cleanPort: Int
        get() = if (drive.port > 0) drive.port else 21

    private fun resolveRemotePath(virtualPath: String): String {
        return PathUtils.join(drive.basePath.ifBlank { "/" }, virtualPath)
    }

    private class FtpSession(val socket: Socket, val reader: BufferedReader, val writer: BufferedWriter) : AutoCloseable {
        fun readResponse(): Pair<Int, String> {
            val first = reader.readLine() ?: throw IllegalStateException("FTP connection closed unexpectedly")
            val code = first.take(3).toIntOrNull() ?: 0
            val sb = StringBuilder(first)
            if (first.length >= 4 && first[3] == '-') {
                val endPrefix = "$code "
                while (true) {
                    val line = reader.readLine() ?: break
                    sb.append('\n').append(line)
                    if (line.startsWith(endPrefix)) break
                }
            }
            return code to sb.toString()
        }

        fun sendCommand(cmd: String): Pair<Int, String> {
            writer.write("$cmd\r\n")
            writer.flush()
            return readResponse()
        }

        fun openPassiveSocket(fallbackHost: String): Socket {
            val (code, resp) = sendCommand("PASV")
            if (code != 227) throw IllegalStateException("FTP PASV failed ($code): $resp")
            val start = resp.indexOf('(')
            val end = resp.indexOf(')', start + 1)
            if (start < 0 || end < 0) throw IllegalStateException("Malformed PASV response: $resp")
            val nums = resp.substring(start + 1, end).split(',').mapNotNull { it.trim().toIntOrNull() }
            if (nums.size != 6) throw IllegalStateException("Invalid PASV endpoint: $resp")
            val host = "${nums[0]}.${nums[1]}.${nums[2]}.${nums[3]}"
            val port = nums[4] * 256 + nums[5]
            return Socket().apply {
                connect(InetSocketAddress(if (host == "0.0.0.0") fallbackHost else host, port), 15_000)
                soTimeout = 30_000
            }
        }

        override fun close() {
            runCatching {
                writer.write("QUIT\r\n")
                writer.flush()
            }
            runCatching { socket.close() }
        }
    }

    private inline fun <T> withSession(block: (FtpSession) -> T): T {
        if (cleanHost.isBlank()) throw IllegalStateException("FTP host is required")
        val socket = Socket()
        socket.connect(InetSocketAddress(cleanHost, cleanPort), 12_000)
        socket.soTimeout = 25_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        return FtpSession(socket, reader, writer).use { session ->
            val (bannerCode, banner) = session.readResponse()
            if (bannerCode !in 200..299) throw IllegalStateException("FTP rejected connection ($bannerCode): $banner")

            val user = if (drive.anonymousFtp || drive.username.isBlank()) "anonymous" else drive.username
            val pass = if (drive.anonymousFtp || drive.username.isBlank()) "guest@airmount.app" else password

            val (userCode, userResp) = session.sendCommand("USER $user")
            if (userCode == 331) {
                val (passCode, passResp) = session.sendCommand("PASS $pass")
                if (passCode !in 200..299) throw IllegalStateException("FTP login failed ($passCode): $passResp")
            } else if (userCode !in 200..299) {
                throw IllegalStateException("FTP USER failed ($userCode): $userResp")
            }

            session.sendCommand("TYPE I")
            block(session)
        }
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        withSession { session ->
            val remotePath = resolveRemotePath(path)
            val dataSocket = session.openPassiveSocket(cleanHost)
            val (cmdCode, cmdResp) = session.sendCommand("LIST $remotePath")
            if (cmdCode !in listOf(125, 150)) {
                dataSocket.close()
                throw IllegalStateException("FTP LIST failed ($cmdCode): $cmdResp")
            }
            val lines = mutableListOf<String>()
            dataSocket.use { ds ->
                BufferedReader(InputStreamReader(ds.getInputStream(), Charsets.UTF_8)).useLines { seq ->
                    seq.forEach { if (it.isNotBlank()) lines.add(it) }
                }
            }
            session.readResponse() // 226 Transfer complete
            parseUnixList(lines, path)
        }
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        downloadToStream(path, out) { copied, _ ->
            if (copied > maxBytes) throw IllegalStateException("File exceeds preview limit")
        }
        out.toByteArray()
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) {
        uploadFromStream(path, ByteArrayInputStream(data), data.size.toLong(), mimeType)
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        withSession { session ->
            val remotePath = resolveRemotePath(path)
            val dataSocket = session.openPassiveSocket(cleanHost)
            val (cmdCode, cmdResp) = session.sendCommand("RETR $remotePath")
            if (cmdCode !in listOf(125, 150)) {
                dataSocket.close()
                throw IllegalStateException("FTP RETR failed ($cmdCode): $cmdResp")
            }
            var copied = 0L
            dataSocket.use { ds ->
                ds.getInputStream().use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        copied += read
                        onProgress(copied, -1L)
                    }
                }
            }
            output.flush()
            session.readResponse()
            copied
        }
    }

    override suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        ensureWritable()
        withSession { session ->
            val remotePath = resolveRemotePath(path)
            val dataSocket = session.openPassiveSocket(cleanHost)
            val (cmdCode, cmdResp) = session.sendCommand("STOR $remotePath")
            if (cmdCode !in listOf(125, 150)) {
                dataSocket.close()
                throw IllegalStateException("FTP STOR failed ($cmdCode): $cmdResp")
            }
            var copied = 0L
            dataSocket.use { ds ->
                ds.getOutputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        copied += read
                        onProgress(copied, totalBytes)
                    }
                    out.flush()
                }
            }
            session.readResponse()
            copied
        }
    }

    override suspend fun createFolder(parentPath: String, folderName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        withSession { session ->
            val target = resolveRemotePath(PathUtils.join(parentPath, folderName))
            val (code, resp) = session.sendCommand("MKD $target")
            if (code !in 200..299) throw IllegalStateException("FTP MKD failed ($code): $resp")
        }
    }

    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        withSession { session ->
            val from = resolveRemotePath(path)
            val to = resolveRemotePath(PathUtils.join(PathUtils.parentOf(path), newName.trim()))
            val (c1, r1) = session.sendCommand("RNFR $from")
            if (c1 !in 300..399) throw IllegalStateException("FTP RNFR failed ($c1): $r1")
            val (c2, r2) = session.sendCommand("RNTO $to")
            if (c2 !in 200..299) throw IllegalStateException("FTP RNTO failed ($c2): $r2")
        }
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        ensureWritable()
        withSession { session ->
            val target = resolveRemotePath(path)
            val cmd = if (isDirectory) "RMD $target" else "DELE $target"
            val (code, resp) = session.sendCommand(cmd)
            if (code !in 200..299) throw IllegalStateException("FTP delete failed ($code): $resp")
        }
    }

    override suspend fun getStorageInfo(): StorageQuota? = null

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (cleanHost.isBlank()) {
            return@withContext ConnectionTestResult(false, "FTP host is required", 0L)
        }
        val start = System.currentTimeMillis()
        runCatching {
            val count = list("/").size
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            BlackBoxLogger.log(
                level = BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "FTP",
                state = "TEST_OK_UNENCRYPTED",
                message = "FTP_TEST_OK letter=${drive.normalizedLetter} items=$count tls=false latency_ms=$elapsed",
                meta = mapOf("items" to count, "tls" to false, "latency_ms" to elapsed)
            )
            ConnectionTestResult(
                success = true,
                message = "FTP connected ($count items in root)",
                latencyMs = elapsed
            )
        }.getOrElse { e ->
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            BlackBoxLogger.log(
                level = BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "FTP",
                state = "TEST_FAILED",
                message = "FTP_TEST_FAIL letter=${drive.normalizedLetter} err=${e::class.java.simpleName} latency_ms=$elapsed",
                meta = mapOf("error_class" to e::class.java.simpleName, "latency_ms" to elapsed)
            )
            ConnectionTestResult(
                success = false,
                message = e.message ?: "Unable to connect to FTP server",
                latencyMs = elapsed
            )
        }
    }

    private fun parseUnixList(lines: List<String>, basePath: String): List<RemoteFile> {
        val result = mutableListOf<RemoteFile>()
        val unixRegex = Regex("""^([dl\-][rwxstST\-]{9})\s+\d+\s+\S+\s+\S+\s+(\d+)\s+([A-Za-z]{3}\s+\d{1,2}\s+[\d:]{4,5})\s+(.+)$""")
        val dosRegex = Regex("""^(\d{2}-\d{2}-\d{2,4}\s+\d{2}:\d{2}[AP]M)\s+(<DIR>|\d+)\s+(.+)$""", RegexOption.IGNORE_CASE)

        for (line in lines) {
            val u = unixRegex.find(line)
            if (u != null) {
                val perms = u.groupValues[1]
                val size = u.groupValues[2].toLongOrNull() ?: 0L
                val dateStr = u.groupValues[3]
                val rawName = u.groupValues[4].substringBefore(" -> ").trim()
                if (rawName == "." || rawName == "..") continue
                val isDir = perms.startsWith('d')
                result.add(
                    RemoteFile(
                        name = rawName,
                        path = PathUtils.join(basePath, rawName),
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else size,
                        lastModifiedMs = parseUnixDate(dateStr),
                        mimeType = if (isDir) "vnd.android.document/directory" else guessMimeType(rawName)
                    )
                )
                continue
            }
            val d = dosRegex.find(line)
            if (d != null) {
                val sizeOrDir = d.groupValues[2]
                val isDir = sizeOrDir.equals("<DIR>", ignoreCase = true)
                val name = d.groupValues[3].trim()
                if (name == "." || name == "..") continue
                result.add(
                    RemoteFile(
                        name = name,
                        path = PathUtils.join(basePath, name),
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else sizeOrDir.toLongOrNull() ?: 0L,
                        lastModifiedMs = 0L,
                        mimeType = if (isDir) "vnd.android.document/directory" else guessMimeType(name)
                    )
                )
            }
        }
        return result
    }

    private fun parseUnixDate(dateStr: String): Long {
        val clean = dateStr.replace(Regex("\\s+"), " ").trim()
        val year = Calendar.getInstance().get(Calendar.YEAR)
        return runCatching {
            if (clean.contains(':')) {
                SimpleDateFormat("MMM d HH:mm yyyy", Locale.US).parse("$clean $year")?.time ?: 0L
            } else {
                SimpleDateFormat("MMM d yyyy", Locale.US).parse(clean)?.time ?: 0L
            }
        }.getOrDefault(0L)
    }

    private fun ensureWritable() {
        if (drive.readOnly) throw IllegalStateException("Drive ${drive.normalizedLetter} is mounted Read-Only")
    }
}
