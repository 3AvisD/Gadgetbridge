package nodomain.freeyourgadget.gadgetbridge.service.devices.airoha

import nodomain.freeyourgadget.gadgetbridge.util.GB
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RacePacket(
    val type: RaceType,
    val opcode: Int,
    val payload: ByteArray = byteArrayOf(),
) {

    /**
     * The first payload byte of a response/indication, or null if the payload is empty.
     */
    val status: Int?
        get() = payload.firstOrNull()?.toInt()?.and(0xFF)

    fun encode(): ByteArray = ByteBuffer.allocate(HEADER_SIZE + payload.size)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(HEAD)
        .put(type.code)
        .putShort((OPCODE_SIZE + payload.size).toShort())
        .putShort(opcode.toShort())
        .put(payload)
        .array()

    override fun toString(): String =
        "RacePacket(type=$type, opcode=0x%04x, payload=%s)".format(opcode, GB.hexdump(payload))

    companion object {
        const val HEAD: Byte = 0x05

        private const val HEADER_SIZE = 6
        private const val OPCODE_SIZE = 2

        private val LOG = LoggerFactory.getLogger(RacePacket::class.java)

        /**
         * Decode one packet from the current buffer position.
         * Returns null and keeps the position when the packet is not complete.
         * Returns null and skips the bytes of an invalid packet.
         */
        fun decode(buf: ByteBuffer): RacePacket? {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < HEADER_SIZE) {
                return null
            }
            val start = buf.position()

            val head = buf.get()
            if (head != HEAD) {
                LOG.warn("Unexpected RACE packet first byte 0x{}, skipping 1b", "%02x".format(head))
                return null
            }

            val typeCode = buf.get()
            val length = buf.getShort().toInt() and 0xFFFF
            if (length < OPCODE_SIZE) {
                LOG.warn("Invalid length {}", length)
                return null
            }
            if (buf.remaining() < length) {
                // Not enough bytes yet
                buf.position(start)
                return null
            }

            val opcode = buf.getShort().toInt() and 0xFFFF
            val payload = ByteArray(length - OPCODE_SIZE)
            buf.get(payload)

            val type = RaceType.fromCode(typeCode) ?: run {
                LOG.warn("Unknown RACE type 0x{} for opcode 0x{}", "%02x".format(typeCode), "%04x".format(opcode))
                return null
            }
            return RacePacket(type, opcode, payload)
        }
    }
}
