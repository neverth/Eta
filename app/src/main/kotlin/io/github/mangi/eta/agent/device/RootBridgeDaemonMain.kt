package io.github.mangi.eta.agent.device

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * 独立运行于 uid=0（通过 app_process 由 /data/adb/service.d/eta-root-bridge.sh 拉起）的本地回环 Root 守护桥。
 *
 * 设计目的：
 * 1. 在未解 BL 的 ColorOS 17 / 一加 16 临时 Root 环境下，普通 App UID 直接 execve("/data/adb/ksud") 会被
 *    原厂内核 oplus_secure_guard_new 拦截查杀；本守护自身已是 uid=0，派生的子进程天然绕开该拦截。
 * 2. 仅绑定 127.0.0.1 随机空闲端口，使用 256-bit 随机 Token 鉴权；端口与 Token 仅写入 Eta 私有目录
 *    (.eta_root_bridge.json, chmod 600, 属主为 Eta UID)，其他第三方 App 既不可读也不可连接。
 */
object RootBridgeDaemonMain {

    internal const val MAGIC = 0x45544142 // "ETAB"
    internal const val PROTOCOL_VERSION: Byte = 1

    internal const val FRAME_STDIN: Byte = 0x01
    internal const val FRAME_STDIN_EOF: Byte = 0x02
    internal const val FRAME_KILL: Byte = 0x03

    internal const val FRAME_STDOUT: Byte = 0x11
    internal const val FRAME_STDERR: Byte = 0x12
    internal const val FRAME_EXIT: Byte = 0x13

    private const val MAX_CMD_BYTES = 2 * 1024 * 1024
    private const val MAX_FRAME_BYTES = 512 * 1024

    @JvmStatic
    fun main(args: Array<String>) {
        val configPath = args.getOrNull(0)?.takeIf { it.isNotBlank() }
            ?: "/data/data/io.github.mangi.eta/files/.eta_root_bridge.json"
        val ownerUid = args.getOrNull(1)?.toIntOrNull()
        val ownerGid = args.getOrNull(2)?.toIntOrNull()
        runServer(File(configPath), ownerUid, ownerGid)
    }

    internal fun startInBackgroundForTest(configFile: File): ServerSocket {
        val token = generateToken()
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        writeConfigFile(configFile, server.localPort, token, ownerUid = null, ownerGid = null)
        val pool = Executors.newCachedThreadPool()
        val acceptThread = Thread({
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    pool.execute { handleClient(socket, token) }
                }
            } catch (_: Throwable) {
                // server closed
            } finally {
                pool.shutdownNow()
            }
        }, "eta-root-bridge-accept")
        acceptThread.isDaemon = true
        acceptThread.start()
        return server
    }

    private fun runServer(configFile: File, ownerUid: Int?, ownerGid: Int?) {
        val token = generateToken()
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        writeConfigFile(configFile, server.localPort, token, ownerUid, ownerGid)
        System.out.println("ETA_ROOT_BRIDGE_READY port=${server.localPort} config=${configFile.absolutePath}")
        System.out.flush()

        val pool = Executors.newCachedThreadPool()
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { server.close() }
            runCatching { configFile.delete() }
            pool.shutdownNow()
        })

        try {
            while (!server.isClosed) {
                val client = server.accept()
                pool.execute { handleClient(client, token) }
            }
        } finally {
            runCatching { server.close() }
            runCatching { configFile.delete() }
            pool.shutdownNow()
        }
    }

    private fun handleClient(socket: Socket, expectedToken: String) {
        var child: Process? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 16 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))

            val magic = input.readInt()
            val version = input.readByte()
            if (magic != MAGIC || version != PROTOCOL_VERSION) {
                return
            }
            val tokenLen = input.readUnsignedShort()
            if (tokenLen == 0 || tokenLen > 256) return
            val tokenBytes = ByteArray(tokenLen)
            input.readFully(tokenBytes)
            if (!MessageDigest.isEqual(tokenBytes, expectedToken.toByteArray(Charsets.UTF_8))) {
                return
            }

            val mergeStderr = input.readByte().toInt() != 0
            val cmdLen = input.readInt()
            if (cmdLen <= 0 || cmdLen > MAX_CMD_BYTES) return
            val cmdBytes = ByteArray(cmdLen)
            input.readFully(cmdBytes)
            val command = cmdBytes.toString(Charsets.UTF_8)

            // 握手完成，放开读超时以支持长驻交互式 shell/PTY 会话
            socket.soTimeout = 0

            val shellPath = if (File("/system/bin/sh").canExecute()) "/system/bin/sh" else "/bin/sh"
            val proc = ProcessBuilder(shellPath, "-c", command)
                .redirectErrorStream(mergeStderr)
                .start()
            child = proc

            val writeLock = Any()
            val clientClosed = AtomicBoolean(false)

            fun sendFrame(type: Byte, data: ByteArray, length: Int) {
                if (clientClosed.get()) return
                synchronized(writeLock) {
                    if (clientClosed.get()) return
                    try {
                        output.writeByte(type.toInt())
                        output.writeInt(length)
                        if (length > 0) output.write(data, 0, length)
                        output.flush()
                    } catch (_: Throwable) {
                        clientClosed.set(true)
                    }
                }
            }

            fun pumpStream(stream: InputStream, frameType: Byte): Thread = Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        if (n > 0) sendFrame(frameType, buf, n)
                    }
                } catch (_: Throwable) {
                    // process closed stream
                }
            }, "eta-bridge-pump-$frameType").apply {
                isDaemon = true
                start()
            }

            val stdoutThread = pumpStream(proc.inputStream, FRAME_STDOUT)
            val stderrThread = if (!mergeStderr) pumpStream(proc.errorStream, FRAME_STDERR) else null

            val stdinThread = Thread({
                try {
                    while (true) {
                        val frameType = input.readByte()
                        when (frameType) {
                            FRAME_STDIN -> {
                                val len = input.readInt()
                                if (len < 0 || len > MAX_FRAME_BYTES) break
                                if (len > 0) {
                                    val data = ByteArray(len)
                                    input.readFully(data)
                                    proc.outputStream.write(data)
                                    proc.outputStream.flush()
                                }
                            }
                            FRAME_STDIN_EOF -> {
                                runCatching { proc.outputStream.close() }
                            }
                            FRAME_KILL -> {
                                runCatching { proc.destroyForcibly() }
                                break
                            }
                            else -> break
                        }
                    }
                } catch (_: EOFException) {
                    // client disconnected
                } catch (_: Throwable) {
                    // socket closed or broken pipe
                } finally {
                    runCatching { proc.outputStream.close() }
                }
            }, "eta-bridge-stdin").apply {
                isDaemon = true
                start()
            }

            val exitCode = proc.waitFor()
            stdoutThread.join(5_000)
            stderrThread?.join(5_000)

            synchronized(writeLock) {
                if (!clientClosed.get()) {
                    runCatching {
                        output.writeByte(FRAME_EXIT.toInt())
                        output.writeInt(exitCode)
                        output.flush()
                    }
                }
            }
            stdinThread.interrupt()
        } catch (_: Throwable) {
            // ignore broken client connections
        } finally {
            runCatching { child?.destroyForcibly() }
            runCatching { socket.close() }
        }
    }

    private fun writeConfigFile(
        configFile: File,
        port: Int,
        token: String,
        ownerUid: Int?,
        ownerGid: Int?,
    ) {
        configFile.parentFile?.mkdirs()
        val pid = runCatching { android.os.Process.myPid() }
            .getOrElse { runCatching { ProcessHandle.current().pid().toInt() }.getOrDefault(-1) }
        val payload = JSONObject()
            .put("port", port)
            .put("token", token)
            .put("pid", pid)
            .toString()
        val tmp = File(configFile.parentFile, "${configFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
        if (ownerUid != null && ownerGid != null) {
            runCatching {
                val chmodCmd = "chown $ownerUid:$ownerGid '${configFile.absolutePath}' && chmod 600 '${configFile.absolutePath}'"
                ProcessBuilder("/system/bin/sh", "-c", chmodCmd).start().waitFor()
            }
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
    }
}
