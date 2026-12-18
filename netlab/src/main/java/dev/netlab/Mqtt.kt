package dev.netlab

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.sink
import okio.source
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor

/** A single clean session against echo.py, with no credentials or retained messages. */
data class MqttSample(val host: String, val v5: Boolean) : Sample {
    override val method = "MQTT"
    override val scene = Scene.Streams
    private val version = if (v5) "5.0" else "3.1.1"
    private val topic = if (v5) "netlab/item" else "netlab/stock"
    private val payload = if (v5) itemBytes else """{"name":"Lime","stock":12}""".encodeUtf8()
    override val title = "MQTT $version · " + if (v5) "Protobuf" else "JSON"
    override val url = "mqtt://$host:8767/$topic"
    override val path = url
    override val hint = "在消息历史筛选 $topic，对照两个方向的 PUBLISH 和 PINGREQ / PINGRESP。"

    fun describe(id: String) = "Client ID  netlab-$id\n主题  $topic\nQoS 0\n\n" + preview()
    private fun preview() = if (v5) payload.hex() else payload.utf8()

    suspend fun send(id: String, executor: Executor): Exchange = withTimeoutOrNull(12_000) {
        suspendCancellableCoroutine { continuation ->
            val socket = Socket()
            continuation.invokeOnCancellation { socket.close() }
            executor.execute {
                continuation.resumeWith(runCatching { socket.use { exchange(it, id) } })
            }
        }
    } ?: throw IOException("等待 MQTT 回显超时")

    private fun exchange(socket: Socket, id: String): Exchange {
        socket.soTimeout = 6_000
        socket.connect(InetSocketAddress(host, 8767), 6_000)
        val input = socket.source().buffer()
        val output = socket.sink().buffer()

        // All fixture packets have a one-byte Remaining Length. Read exactly
        // the expected reply, never allocate from a peer-provided length.
        fun packet(kind: Int, body: Buffer.() -> Unit = {}): ByteString {
            val data = Buffer().apply(body)
            require(data.size < 128)
            return Buffer().writeByte(kind).writeByte(data.size.toInt()).write(data.readByteString()).readByteString()
        }
        fun Buffer.field(value: String) = writeShort(value.length).writeUtf8(value) // ASCII fixture names
        fun Buffer.properties() { if (v5) writeByte(0) }
        fun transact(message: ByteString, reply: ByteString) {
            output.write(message).flush()
            if (input.readByteString(reply.size.toLong()) != reply) throw IOException("MQTT 应答与样本不符")
        }
        transact(packet(0x10) {
            field("MQTT").writeByte(if (v5) 5 else 4).writeByte(2).writeShort(30)
            properties()
            field("netlab-$id")
        }, packet(0x20) { writeShort(0); properties() })
        transact(packet(0x82) {
            writeShort(1)
            properties()
            field(topic).writeByte(0)
        }, packet(0x90) { writeShort(1); properties(); writeByte(0) })
        val publish = packet(0x30) { field(topic); properties(); write(payload) }
        transact(publish, publish)
        transact(packet(0xc0), packet(0xd0))
        output.write(packet(0xe0)).flush()
        return Exchange(0, "MQTT $version", payload.size.toLong(),
            "CONNACK 0 · SUBACK 0 · PUBLISH · PINGRESP\n主题  $topic", preview())
    }
}
