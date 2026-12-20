package io.github.mangi.eta.agent.device

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * 本地 Root 守护桥客户端。
 * 优先通过 127.0.0.1 + 私有 Token 连接到 uid=0 的 [RootBridgeDaemonMain] 派生 Root 子进程；
 * 若守护未运行，则平滑回退到传统 ProcessBuilder("su", "-c", command)。
 */
internal object RootBridgeClient {

    internal const val CONFIG_FILE_NAME = ".eta_root_bridge.json"
    private const val CONNECT_TIMEOUT_MS = 2_000
    private const val PIPE_BUFFER_BYTES = 64 * 1024

    @Volatile
    private var configFile: File? = null

    fun init(context: Context) {
        configFile = File(context.applicationContext.filesDir, CONFIG_FILE_NAME)
    }

    internal fun setConfigFileForTest(file: File?) {
        configFile = file
    }

    fun isConfigured(): Boolean {
        val file = configFile ?: return false
        return file.isFile && file.canRead()
    }

    /**
     * 启动一个 Root 子进程。优先走本机 Root 守护桥，不可用时自动回退原生 su。
     */
    @Throws(IOException::class)
    fun startRootCommand(command: String, mergeStderr: Boolean): Process {
        val endpoint = readEndpoint()
        if (endpoint != null) {
            val bridged = runCatching {
                connectBridge(endpoint.first, endpoint.second, command, mergeStderr)
            }.getOrNull()
            if (bridged != null) {
                return bridged
            }
        }
        return ProcessBuilder("su", "-c", command)
            .redirectErrorStream(mergeStderr)
            .start()
    }

    private fun readEndpoint(): Pair<Int, String>? {
        val file = configFile ?: return null
        if (!file.isFile || !file.canRead()) return null
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val port = obj.optInt("port", -1)
            val token = obj.optString("token", "")
            if (port in 1..65535 && token.isNotBlank()) port to token else null
        }.getOrNull()
    }

    private fun connectBridge(
        port: Int,
        token: String,
        command: String,
        mergeStderr: Boolean,
    ): RootBridgeProcess {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))
            val tokenBytes = token.toByteArray(Charsets.UTF_8)
            val cmdBytes = command.toByteArray(Charsets.UTF_8)

            out.writeInt(RootBridgeDaemonMain.MAGIC)
            out.writeByte(RootBridgeDaemonMain.PROTOCOL_VERSION.toInt())
            out.writeShort(tokenBytes.size)
            out.write(tokenBytes)
            out.writeByte(if (mergeStderr) 1 else 0)
            out.writeInt(cmdBytes.size)
            out.write(cmdBytes)
            out.flush()

            return RootBridgeProcess(socket, out)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw if (t is IOException) t else IOException("Root bridge connect failed", t)
        }
    }

    /**
     * 标准 java.lang.Process 的桥接实现，完整支持 stdin / stdout / stderr / waitFor / destroyForcibly。
     */
    private class RootBridgeProcess(
        private val socket: Socket,
        private val socketOut: DataOutputStream,
    ) : Process() {

        private val stdoutPipeOut = PipedOutputStream()
        private val stdoutPipeIn = PipedInputStream(stdoutPipeOut, PIPE_BUFFER_BYTES)
        private val stderrPipeOut = PipedOutputStream()
        private val stderrPipeIn = PipedInputStream(stderrPipeOut, PIPE_BUFFER_BYTES)

        private val writeLock = Any()
        private val stdinClosed = AtomicBoolean(false)
        private val terminated = AtomicBoolean(false)
        private val exitLatch = CountDownLatch(1)
        private val exitCodeValue = AtomicInteger(-1)

        private val stdinStream = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                if (stdinClosed.get() || terminated.get()) throw IOException("stdin closed")
                synchronized(writeLock) {
                    if (stdinClosed.get() || terminated.get()) throw IOException("stdin closed")
                    socketOut.writeByte(RootBridgeDaemonMain.FRAME_STDIN.toInt())
                    socketOut.writeInt(len)
                    socketOut.write(b, off, len)
                    socketOut.flush()
                }
            }

            override fun flush() {
                synchronized(writeLock) {
                    runCatching { socketOut.flush() }
                }
            }

            override fun close() {
                if (!stdinClosed.compareAndSet(false, true)) return
                synchronized(writeLock) {
                    runCatching {
                        socketOut.writeByte(RootBridgeDaemonMain.FRAME_STDIN_EOF.toInt())
                        socketOut.flush()
                    }
                }
            }
        }

        init {
            val readerThread = Thread({
                var code = -1
                try {
                    val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 16 * 1024))
                    while (true) {
                        val frameType = input.readByte()
                        when (frameType) {
                            RootBridgeDaemonMain.FRAME_STDOUT -> {
                                val len = input.readInt()
                                if (len < 0) break
                                if (len > 0) {
                                    val buf = ByteArray(len)
                                    input.readFully(buf)
                                    runCatching {
                                        stdoutPipeOut.write(buf)
                                        stdoutPipeOut.flush()
                                    }
                                }
                            }
                            RootBridgeDaemonMain.FRAME_STDERR -> {
                                val len = input.readInt()
                                if (len < 0) break
                                if (len > 0) {
                                    val buf = ByteArray(len)
                                    input.readFully(buf)
                                    runCatching {
                                        stderrPipeOut.write(buf)
                                        stderrPipeOut.flush()
                                    }
                                }
                            }
                            RootBridgeDaemonMain.FRAME_EXIT -> {
                                code = input.readInt()
                                break
                            }
                            else -> break
                        }
                    }
                } catch (_: EOFException) {
                    // stream closed
                } catch (_: Throwable) {
                    // socket closed or broken
                } finally {
                    exitCodeValue.set(code)
                    terminated.set(true)
                    runCatching { stdoutPipeOut.close() }
                    runCatching { stderrPipeOut.close() }
                    runCatching { socket.close() }
                    exitLatch.countDown()
                }
            }, "eta-bridge-client-reader")
            readerThread.isDaemon = true
            readerThread.start()
        }

        override fun getOutputStream(): OutputStream = stdinStream

        override fun getInputStream(): InputStream = stdoutPipeIn

        override fun getErrorStream(): InputStream = stderrPipeIn

        override fun waitFor(): Int {
            exitLatch.await()
            return exitCodeValue.get()
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            return exitLatch.await(timeout, unit)
        }

        override fun exitValue(): Int {
            if (exitLatch.count > 0) throw IllegalThreadStateException("Process has not exited")
            return exitCodeValue.get()
        }

        override fun isAlive(): Boolean = exitLatch.count > 0

        override fun destroy() {
            sendKillAndClose()
        }

        override fun destroyForcibly(): Process {
            sendKillAndClose()
            return this
        }

        private fun sendKillAndClose() {
            if (terminated.compareAndSet(false, true)) {
                synchronized(writeLock) {
                    runCatching {
                        socketOut.writeByte(RootBridgeDaemonMain.FRAME_KILL.toInt())
                        socketOut.flush()
                    }
                }
                runCatching { socket.close() }
            }
        }
    }
}
