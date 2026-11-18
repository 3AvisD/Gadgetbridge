package nodomain.freeyourgadget.gadgetbridge.service.devices.airoha

enum class RaceType(val code: Byte) {
    REQUEST(0x5a),
    RESPONSE(0x5b),
    REQUEST_NO_RESPONSE(0x5c),
    INDICATION(0x5d),
    ;

    companion object {
        fun fromCode(code: Byte): RaceType? = entries.firstOrNull { it.code == code }
    }
}
