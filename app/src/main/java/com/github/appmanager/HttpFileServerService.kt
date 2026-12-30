package com.github.appmanager

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.github.appmanager.im.ChatSerializer
import com.github.appmanager.im.ChatService
import com.github.appmanager.im.FileBatchDeleteRequest
import com.github.appmanager.im.FileBatchDeleteResponse
import com.github.appmanager.im.FileDeleteRequest
import com.github.appmanager.im.FileHashResponse
import com.github.appmanager.im.FileInfoResponse
import com.github.appmanager.im.FileMkdirRequest
import com.github.appmanager.im.FileOpResponse
import com.github.appmanager.im.FileRenameRequest
import com.github.appmanager.im.FileService
import com.github.appmanager.im.FileUploadRequest
import com.github.appmanager.im.FileZipRequest
import kotlinx.serialization.json.Json
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class HttpFileServerService : Service() {
    companion object {
        const val TAG = "HttpFileServerService"
        const val CHANNEL_ID = "HttpFileServerChannel"
        var serverPort: Int = 8080
        var wsPort: Int = 8081

        @Volatile
        private var httpRunning = false
        private var serverThread: Thread? = null

        /** HTTP 服务开始监听的时间（毫秒），未运行时为 0。 */
        @Volatile
        var startedAt: Long = 0L
            private set

        val isRunning: Boolean
            get() = httpRunning && startedAt > 0L
    }

    private var serverSocket: ServerSocket? = null
    private lateinit var chatService: ChatService
    private lateinit var fileService: FileService
    private var wsServer: ImWebSocketServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val fileJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = false
    }

    override fun onCreate() {
        super.onCreate()
        chatService = ChatService(applicationContext)
        fileService = FileService(applicationContext)
        createNotificationChannel()
        startForeground(1, buildNotification())
        acquireWakeLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startHttpServerIfNeeded()
        startWebSocketServerIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        httpRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing server socket", e)
        }
        try {
            wsServer?.stop(1000)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping websocket server", e)
        }
        wsServer = null
        releaseWakeLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 后台/灭屏时 Wi-Fi 射频会休眠、设备可能进入 Doze，
     * 导致远程浏览器发到 :8080 的连接无法送达 serverSocket.accept()（表现为请求一直 pending）。
     * 持有 WifiLock + PARTIAL_WAKE_LOCK，保证射频与 CPU 在服务存活期间始终活跃。
     */
    @SuppressLint("InvalidWakeLockTag")
    private fun acquireWakeLocks() {
        try {
            val wifiManager = getSystemService(WIFI_SERVICE) as WifiManager
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "H4HttpServerWifiLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire WifiLock", e)
        }
        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "H4HttpServerWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(10*60*1000L /*10 minutes*/)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire WakeLock", e)
        }
    }

    private fun releaseWakeLocks() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release WifiLock", e)
        }
        wifiLock = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release WakeLock", e)
        }
        wakeLock = null
    }

    @Synchronized
    private fun startHttpServerIfNeeded() {
        if (httpRunning && serverThread?.isAlive == true) return
        httpRunning = true
        serverThread = Thread { runHttpServer() }.apply {
            name = "H4HttpServer"
            isDaemon = true
            start()
        }
    }

    private fun runHttpServer() {
        try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress("0.0.0.0", serverPort))
            }
            startedAt = System.currentTimeMillis()
            Log.i(TAG, "HTTP Server started on port $serverPort")

            while (httpRunning) {
                try {
                    val socket = serverSocket?.accept()
                    if (socket != null) {
                        Thread { handleConnection(socket) }.apply {
                            name = "H4HttpClient"
                            isDaemon = true
                            start()
                        }
                    }
                } catch (e: Exception) {
                    if (httpRunning) {
                        Log.e(TAG, "Error accepting connection", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Server error", e)
        } finally {
            httpRunning = false
            startedAt = 0L
            serverThread = null
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val buffer = ByteArray(8192)
            val bytesRead = socket.inputStream.read(buffer)
            if (bytesRead <= 0) return

            val request = String(buffer, 0, bytesRead, StandardCharsets.UTF_8)
            val firstLine = request.lineSequence().firstOrNull().orEmpty()
            val parts = firstLine.split(Regex("\\s+"))
            if (parts.size < 2) return

            val method = parts[0].uppercase()
            val rawPathOnly = parts[1].substringBefore('?')
            val queryString = parts[1].substringAfter('?', "")
            val path = decodeUri(rawPathOnly)

            if (method == "OPTIONS") {
                sendResponse(socket, 204, "text/plain", "")
                return
            }

            if (method != "GET" && method != "POST") {
                sendResponse(socket, 405, "text/plain", "Method not allowed")
                return
            }

            when {
                path == "/" || path == "/index.html" -> serveAsset(
                    socket, "index.html", "text/html; charset=utf-8"
                )

                path == "/file.html" -> serveAsset(socket, "file.html", "text/html; charset=utf-8")
                path == "/api/info" -> handleGetInfo(socket)
                path.startsWith("/api/upload") && method == "POST" -> handleUpload(
                    socket, buffer, bytesRead
                )

                rawPathOnly.startsWith("/files/") -> {
                    val fileName = decodeUri(rawPathOnly.removePrefix("/files/"))
                    serveFileFromCache(socket, fileName)
                }

                path == "/api/files/list" && method == "GET" -> handleFileList(socket, queryString)
                path == "/api/files/download" && method == "GET" -> handleFileDownload(
                    socket, queryString, request
                )

                path == "/api/files/info" && method == "GET" -> handleFileInfo(socket, queryString)
                path == "/api/files/hash" && method == "GET" -> handleFileHash(socket, queryString)
                path == "/api/files/upload" && method == "POST" -> handleFileUpload(
                    socket, buffer, bytesRead
                )

                path == "/api/files/delete" && method == "POST" -> handleFileOp(
                    socket, buffer, bytesRead, ::handleFileDelete
                )

                path == "/api/files/delete-batch" && method == "POST" -> handleFileDeleteBatch(
                    socket, buffer, bytesRead
                )

                path == "/api/files/zip" && method == "POST" -> handleFileZip(
                    socket, buffer, bytesRead
                )

                path == "/api/files/rename" && method == "POST" -> handleFileOp(
                    socket, buffer, bytesRead, ::handleFileRename
                )

                path == "/api/files/mkdir" && method == "POST" -> handleFileOp(
                    socket, buffer, bytesRead, ::handleFileMkdir
                )

                else -> sendResponse(socket, 404, "text/plain", "Not found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling connection", e)
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleGetInfo(socket: Socket) {
        val localId = jsonEscape(chatService.getDeviceId())
        val serverIp = getLocalIpAddress()
        val info =
            "{\"baseUrl\":\"http://$serverIp:$serverPort\",\"wsUrl\":\"ws://$serverIp:$wsPort\",\"localId\":\"$localId\"}"
        sendResponse(socket, 200, "application/json; charset=utf-8", info)
    }

    private fun handleUpload(socket: Socket, raw: ByteArray, rawLen: Int) {
        try {
            val body = readRequestBody(socket, raw, rawLen)
            val upload = ChatSerializer.deserializeUpload(body)
            if (upload == null) {
                sendResponse(
                    socket, 400, "application/json", "{\"error\":\"invalid upload request\"}"
                )
                return
            }

            val storedName = chatService.storeUploadedFile(upload.name, upload.data)
            val serverIp = getLocalIpAddress()
            val url = "http://$serverIp:$serverPort/files/${Uri.encode(storedName)}"
            sendResponse(
                socket,
                200,
                "application/json; charset=utf-8",
                "{\"success\":true,\"url\":\"${jsonEscape(url)}\",\"fileName\":\"${
                    jsonEscape(
                        storedName
                    )
                }\"}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Upload failed", e)
            sendResponse(
                socket,
                500,
                "application/json",
                "{\"error\":\"${jsonEscape(e.message ?: "upload failed")}\"}"
            )
        }
    }

    // ---------- 文件管理器接口 ----------

    private fun parseQueryDir(query: String): String {
        // 形如 dir=a/b；取值并 URL 解码，默认空串（根目录）
        return query.split("&").firstOrNull { it.startsWith("dir=") }?.removePrefix("dir=")
            ?.let { decodeUri(it) } ?: ""
    }

    private fun parseQueryPath(query: String): String {
        return query.split("&").firstOrNull { it.startsWith("path=") }?.removePrefix("path=")
            ?.let { decodeUri(it) } ?: ""
    }

    private fun handleFileList(socket: Socket, query: String) {
        val dir = parseQueryDir(query)
        if (!fileService.isPermissionGranted()) {
            sendResponse(
                socket,
                403,
                "application/json; charset=utf-8",
                "{\"success\":false,\"cwd\":\"\",\"entries\":[],\"code\":\"PERMISSION_DENIED\"}"
            )
            return
        }
        val result = fileService.list(dir)
        if (result == null) {
            sendResponse(
                socket,
                404,
                "application/json; charset=utf-8",
                "{\"success\":false,\"cwd\":\"\",\"entries\":[],\"code\":\"NOT_FOUND\"}"
            )
            return
        }
        val [cwd, entries] = result
        val entriesJson = entries.joinToString(",", "[", "]") { e ->
            "{\"name\":\"${jsonEscape(e.name)}\",\"isDir\":${e.isDir},\"size\":${e.size},\"modified\":${e.modified}}"
        }
        val body = "{\"success\":true,\"cwd\":\"${jsonEscape(cwd)}\",\"entries\":$entriesJson}"
        sendResponse(socket, 200, "application/json; charset=utf-8", body)
    }

    private fun handleFileInfo(socket: Socket, query: String) {
        val response = if (!fileService.isPermissionGranted()) {
            FileInfoResponse(success = false, code = FileService.CODE_PERMISSION_DENIED)
        } else {
            fileService.info(parseQueryPath(query))?.let { info ->
                FileInfoResponse(
                    success = true,
                    info = if (info.isDir) info else info.copy(mimeType = getMimeType(info.name)),
                )
            } ?: FileInfoResponse(success = false, code = FileService.CODE_NOT_FOUND)
        }
        val status = if (response.success) 200 else opStatus(FileOpResponse(false, code = response.code))
        sendResponse(
            socket, status, "application/json; charset=utf-8",
            fileJson.encodeToString(FileInfoResponse.serializer(), response),
        )
    }

    /** 读完整个文件计算摘要，大文件可能耗时数秒到数十秒；每个连接独立线程，不阻塞其他请求。 */
    private fun handleFileHash(socket: Socket, query: String) {
        val response = fileService.hash(parseQueryPath(query))
        val status = if (response.success) 200 else opStatus(FileOpResponse(false, code = response.code))
        sendResponse(
            socket, status, "application/json; charset=utf-8",
            fileJson.encodeToString(FileHashResponse.serializer(), response),
        )
    }

    private fun handleFileDownload(socket: Socket, query: String, request: String) {
        val rel = parseQueryPath(query)
        if (!fileService.isPermissionGranted()) {
            sendResponse(socket, 403, "text/plain", "Permission denied")
            return
        }
        val file = fileService.resolveForDownload(rel)
        if (file == null) {
            sendResponse(socket, 404, "text/plain", "File not found")
            return
        }
        try {
            val forceDownload = query.split("&").any { it == "download=1" }
            val fileLength = file.length()
            val rangeMatch = Regex(
                "^Range:\\s*bytes=(\\d*)-(\\d*)\\s*$",
                setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
            ).find(request)
            var start = 0L
            var end = fileLength - 1
            if (rangeMatch != null && fileLength > 0) {
                val startText = rangeMatch.groupValues[1]
                val endText = rangeMatch.groupValues[2]
                if (startText.isEmpty()) {
                    val suffixLength = endText.toLongOrNull() ?: 0L
                    start = (fileLength - suffixLength).coerceAtLeast(0)
                } else {
                    start = startText.toLongOrNull() ?: 0L
                    end = endText.toLongOrNull()?.coerceAtMost(fileLength - 1) ?: (fileLength - 1)
                }
            }
            if ((fileLength == 0L && rangeMatch != null) || (fileLength > 0 && (start !in 0..<fileLength || end < start))) {
                val response =
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileLength\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                socket.outputStream.write(response.toByteArray(StandardCharsets.UTF_8))
                socket.outputStream.flush()
                return
            }
            val partial = rangeMatch != null && fileLength > 0
            val contentLength = if (fileLength == 0L) 0L else end - start + 1
            val response = StringBuilder()
            response.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            response.append("Content-Type: ${getMimeType(file.name)}\r\n")
            response.append("Content-Length: $contentLength\r\n")
            response.append("Accept-Ranges: bytes\r\n")
            if (partial) response.append("Content-Range: bytes $start-$end/$fileLength\r\n")
            val disposition = if (forceDownload) "attachment" else "inline"
            response.append("Content-Disposition: $disposition; filename*=UTF-8''${Uri.encode(file.name)}\r\n")
            val mimeType = getMimeType(file.name)
            if (!forceDownload && (mimeType.startsWith("text/html") || mimeType.startsWith("image/svg+xml"))) {
                response.append("Content-Security-Policy: sandbox\r\n")
            }
            response.append("Access-Control-Allow-Origin: *\r\n")
            response.append("Connection: close\r\n")
            response.append("\r\n")
            socket.outputStream.write(response.toString().toByteArray(StandardCharsets.UTF_8))
            if (contentLength > 0) {
                RandomAccessFile(file, "r").use { input ->
                    input.seek(start)
                    val buffer = ByteArray(64 * 1024)
                    var remaining = contentLength
                    while (remaining > 0) {
                        val read =
                            input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (read < 0) break
                        socket.outputStream.write(buffer, 0, read)
                        remaining -= read
                    }
                }
            }
            socket.outputStream.flush()
        } catch (e: Exception) {
            sendResponse(socket, 500, "text/plain", "Error serving file: ${e.message}")
        }
    }

    private fun handleFileUpload(socket: Socket, raw: ByteArray, rawLen: Int) {
        val body = readRequestBody(socket, raw, rawLen)
        val req = try {
            fileJson.decodeFromString(FileUploadRequest.serializer(), body)
        } catch (_: Exception) {
            null
        }
        if (req == null) {
            sendResponse(
                socket,
                400,
                "application/json; charset=utf-8",
                "{\"success\":false,\"code\":\"INVALID_PATH\"}"
            )
            return
        }
        val res = fileService.upload(req.dir, req.name, req.data)
        sendFileOpResponse(socket, res, if (res.success) 200 else opStatus(res))
    }

    private fun handleFileDelete(body: String): FileOpResponse {
        val req = try {
            fileJson.decodeFromString(FileDeleteRequest.serializer(), body)
        } catch (_: Exception) {
            null
        } ?: return FileOpResponse(success = false, code = "INVALID_PATH")
        return fileService.delete(req.dir, req.name, req.isDir)
    }

    private fun handleFileDeleteBatch(socket: Socket, raw: ByteArray, rawLen: Int) {
        val body = readRequestBody(socket, raw, rawLen)
        val req = try {
            fileJson.decodeFromString(FileBatchDeleteRequest.serializer(), body)
        } catch (_: Exception) {
            null
        }
        val response = if (req == null) {
            FileBatchDeleteResponse(success = false, code = FileService.CODE_INVALID_PATH, message = "非法路径")
        } else {
            fileService.deleteMany(req.dir, req.names)
        }
        val status = when {
            response.success -> 200
            response.deleted > 0 -> 200
            else -> opStatus(FileOpResponse(false, code = response.code ?: FileService.CODE_IO_ERROR))
        }
        sendResponse(
            socket, status, "application/json; charset=utf-8",
            fileJson.encodeToString(FileBatchDeleteResponse.serializer(), response),
        )
    }

    private fun handleFileZip(socket: Socket, raw: ByteArray, rawLen: Int) {
        val body = readRequestBody(socket, raw, rawLen)
        val req = try {
            fileJson.decodeFromString(FileZipRequest.serializer(), body)
        } catch (_: Exception) {
            null
        }
        if (req == null) {
            sendFileOpResponse(socket, FileOpResponse(success = false, code = FileService.CODE_INVALID_PATH, message = "非法路径"), 400)
            return
        }
        val [files, error] = fileService.prepareZip(req.dir, req.names)
        if (files == null) {
            sendFileOpResponse(socket, error, opStatus(error))
            return
        }
        val folderName = req.dir.trim('/').substringAfterLast('/').ifEmpty { "sdcard" }
        val zipName = "${folderName}_${files.size}items.zip"
        try {
            val header = StringBuilder()
            header.append("HTTP/1.1 200 OK\r\n")
            header.append("Content-Type: application/zip\r\n")
            header.append("Transfer-Encoding: chunked\r\n")
            header.append("Content-Disposition: attachment; filename*=UTF-8''${Uri.encode(zipName)}\r\n")
            header.append("Access-Control-Allow-Origin: *\r\n")
            header.append("Connection: close\r\n")
            header.append("\r\n")
            socket.outputStream.write(header.toString().toByteArray(StandardCharsets.UTF_8))
            val chunked = ChunkedOutputStream(socket.outputStream)
            fileService.writeZip(files, chunked)
            chunked.finish()
        } catch (e: Exception) {
            Log.e(TAG, "Zip download failed", e)
        }
    }

    private fun handleFileRename(body: String): FileOpResponse {
        val req = try {
            fileJson.decodeFromString(FileRenameRequest.serializer(), body)
        } catch (_: Exception) {
            null
        } ?: return FileOpResponse(success = false, code = "INVALID_PATH")
        return fileService.rename(req.dir, req.oldName, req.newName)
    }

    private fun handleFileMkdir(body: String): FileOpResponse {
        val req = try {
            fileJson.decodeFromString(FileMkdirRequest.serializer(), body)
        } catch (_: Exception) {
            null
        } ?: return FileOpResponse(success = false, code = "INVALID_PATH")
        return fileService.mkdir(req.dir, req.name)
    }

    private fun handleFileOp(
        socket: Socket, raw: ByteArray, rawLen: Int, op: (String) -> FileOpResponse
    ) {
        val body = readRequestBody(socket, raw, rawLen)
        val res = op(body)
        sendFileOpResponse(socket, res, if (res.success) 200 else opStatus(res))
    }

    private fun sendFileOpResponse(socket: Socket, res: FileOpResponse, status: Int) {
        val pathPart = res.path?.let { ",\"path\":\"${jsonEscape(it)}\"" } ?: ""
        val codePart = res.code?.let { ",\"code\":\"${it}\"" } ?: ""
        val msgPart = res.message?.let { ",\"message\":\"${jsonEscape(it)}\"" } ?: ""
        val body = "{\"success\":${res.success}$pathPart$codePart$msgPart}"
        sendResponse(socket, status, "application/json; charset=utf-8", body)
    }

    private fun opStatus(res: FileOpResponse): Int = when (res.code) {
        "PERMISSION_DENIED" -> 403
        "INVALID_PATH" -> 400
        "NOT_FOUND" -> 404
        "EXISTS" -> 409
        else -> 500
    }

    private fun serveAsset(socket: Socket, assetName: String, contentType: String) {
        try {
            val content = assets.open(assetName).use { input ->
                input.readBytes().toString(StandardCharsets.UTF_8)
            }
            sendResponse(socket, 200, contentType, content)
        } catch (_: Exception) {
            sendResponse(socket, 404, "text/plain", "Asset not found: $assetName")
        }
    }

    /** 边写 zip 边按 HTTP chunked 输出，避免先把整个压缩包落到手机存储。 */
    private class ChunkedOutputStream(private val out: OutputStream) : OutputStream() {
        private val buf = ByteArray(16 * 1024)
        private var count = 0
        private var finished = false

        override fun write(b: Int) {
            buf[count++] = b.toByte()
            if (count == buf.size) flushBuffer()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val n = minOf(remaining, buf.size - count)
                System.arraycopy(b, offset, buf, count, n)
                count += n
                offset += n
                remaining -= n
                if (count == buf.size) flushBuffer()
            }
        }

        override fun flush() {
            flushBuffer()
            out.flush()
        }

        fun finish() {
            if (finished) return
            flushBuffer()
            out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            finished = true
        }

        private fun flushBuffer() {
            if (count == 0) return
            out.write(Integer.toHexString(count).toByteArray(StandardCharsets.US_ASCII))
            out.write(CRLF)
            out.write(buf, 0, count)
            out.write(CRLF)
            count = 0
        }

        companion object {
            private val CRLF = byteArrayOf(13, 10)
        }
    }

    private fun serveFileFromCache(socket: Socket, fileName: String) {
        try {
            val file = chatService.getSharedFile(fileName)
            if (file == null || !file.exists() || !file.isFile) {
                sendResponse(socket, 404, "text/plain", "File not found")
                return
            }

            val response = StringBuilder()
            response.append("HTTP/1.1 200 OK\r\n")
            response.append("Content-Type: ${getMimeType(file.name)}\r\n")
            response.append("Content-Length: ${file.length()}\r\n")
            response.append("Content-Disposition: attachment; filename*=UTF-8''${Uri.encode(file.name)}\r\n")
            response.append("Access-Control-Allow-Origin: *\r\n")
            response.append("Connection: close\r\n")
            response.append("\r\n")

            socket.outputStream.write(response.toString().toByteArray(StandardCharsets.UTF_8))
            file.inputStream().use { input -> input.copyTo(socket.outputStream) }
            socket.outputStream.flush()
        } catch (e: Exception) {
            sendResponse(socket, 500, "text/plain", "Error serving file: ${e.message}")
        }
    }

    private fun readRequestBody(socket: Socket, raw: ByteArray, rawLen: Int): String {
        return try {
            val headerEnd = findHeaderEnd(raw, rawLen)
            if (headerEnd < 0) return ""
            val headerSection = String(raw, 0, headerEnd, StandardCharsets.UTF_8)
            val bodyOffset = headerEnd + 4
            val contentLength = Regex(
                "Content-Length:\\s*(\\d+)",
                RegexOption.IGNORE_CASE
            ).find(headerSection)?.groups?.get(1)?.value?.toIntOrNull() ?: 0

            val alreadyRead = maxOf(0, rawLen - bodyOffset)
            if (contentLength <= 0) {
                return if (alreadyRead > 0) String(
                    raw, bodyOffset, alreadyRead, StandardCharsets.UTF_8
                ) else ""
            }
            if (alreadyRead >= contentLength) {
                return String(raw, bodyOffset, contentLength, StandardCharsets.UTF_8)
            }

            val remainder = contentLength - alreadyRead
            val rest = ByteArray(remainder)
            var read = 0
            while (read < remainder) {
                val n = socket.inputStream.read(rest, read, remainder - read)
                if (n <= 0) break
                read += n
            }
            val full = ByteArray(alreadyRead + read)
            System.arraycopy(raw, bodyOffset, full, 0, alreadyRead)
            System.arraycopy(rest, 0, full, alreadyRead, read)
            String(full, 0, alreadyRead + read, StandardCharsets.UTF_8)
        } catch (_: SocketTimeoutException) {
            ""
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read request body", e)
            ""
        }
    }

    private fun findHeaderEnd(raw: ByteArray, len: Int): Int {
        val end = len - 3
        var i = 0
        while (i < end) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                return i
            }
            i++
        }
        return -1
    }

    private fun sendResponse(
        socket: Socket, statusCode: Int, contentType: String, content: String
    ) {
        try {
            val statusText = when (statusCode) {
                200 -> "OK"
                204 -> "No Content"
                400 -> "Bad Request"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                500 -> "Internal Server Error"
                else -> "Unknown"
            }

            val contentBytes = content.toByteArray(StandardCharsets.UTF_8)
            val response = StringBuilder()
            response.append("HTTP/1.1 $statusCode $statusText\r\n")
            response.append("Content-Type: $contentType\r\n")
            response.append("Content-Length: ${contentBytes.size}\r\n")
            response.append("Access-Control-Allow-Origin: *\r\n")
            response.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            response.append("Access-Control-Allow-Headers: Content-Type\r\n")
            response.append("Connection: close\r\n")
            response.append("\r\n")

            socket.outputStream.write(response.toString().toByteArray(StandardCharsets.UTF_8))
            if (contentBytes.isNotEmpty()) {
                socket.outputStream.write(contentBytes)
            }
            socket.outputStream.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending response", e)
        }
    }

    private fun decodeUri(encoded: String): String {
        return try {
            URLDecoder.decode(encoded, "UTF-8")
        } catch (_: Exception) {
            encoded
        }
    }

    private fun jsonEscape(value: String): String {
        return buildString {
            value.forEach { ch ->
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> {
                        if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
                    }
                }
            }
        }
    }

    private fun getMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".html") -> "text/html; charset=utf-8"
            lower.endsWith(".css") -> "text/css; charset=utf-8"
            lower.endsWith(".js") -> "application/javascript; charset=utf-8"
            lower.endsWith(".json") -> "application/json; charset=utf-8"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".bmp") -> "image/bmp"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".avif") -> "image/avif"
            lower.endsWith(".ico") -> "image/x-icon"
            lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log") || lower.endsWith(
                ".csv"
            ) || lower.endsWith(".xml") || lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(
                ".ini"
            ) || lower.endsWith(".conf") || lower.endsWith(".kt") || lower.endsWith(".java") || lower.endsWith(
                ".py"
            ) || lower.endsWith(".sh") -> "text/plain; charset=utf-8"

            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".ogv") -> "video/ogg"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".3gp") -> "video/3gpp"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") || lower.endsWith(".oga") -> "audio/ogg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".flac") -> "audio/flac"
            lower.endsWith(".opus") -> "audio/opus"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".apk") -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            for (inter in interfaces) {
                if (!inter.isUp || inter.isLoopback) continue
                for (adder in inter.inetAddresses) {
                    if (!adder.isLoopbackAddress && adder is java.net.Inet4Address) {
                        return adder.hostAddress ?: continue
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting local ip", e)
        }
        return "127.0.0.1"
    }

    @Synchronized
    private fun startWebSocketServerIfNeeded() {
        val current = wsServer
        if (current != null && current.isRunning()) return
        try {
            wsServer = ImWebSocketServer(wsPort, chatService).also { server ->
                server.isReuseAddr = true
                server.start()
            }
            Log.i(TAG, "WebSocket server start requested on port $wsPort")
        } catch (e: Exception) {
            wsServer = null
            Log.e(TAG, "Failed to start websocket server", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "HTTP File Server", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "HTTP file server is running"
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID).setContentTitle("H4 IM Server")
            .setContentText("HTTP :$serverPort  /  WS :$wsPort")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).build()
    }
}