/*  Copyright (C) 2026 The Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class ZeppOsJsMessage {
    public static final int HEADER_LENGTH = 16;
    public static final int BINDER_TRANSACTION_LIMIT = 1024 * 1024;
    public static final int MAX_BODY_LENGTH = (BINDER_TRANSACTION_LIMIT / 2 / 4) * 3;
    public static final int TYPE_OPEN = 1;
    public static final int TYPE_CLOSE = 2;
    public static final int TYPE_MESSAGE = 4;
    public static final int PHONE_PORT = 1004;

    public static final int INNER_HEADER_LENGTH = 66;
    public static final int PAYLOAD_TYPE_REQUEST = 1;
    public static final int PAYLOAD_TYPE_RESPONSE = 2;
    public static final int PAYLOAD_TYPE_CALL = 3;
    public static final int CONTENT_TYPE_JSON = 2;

    /** ZML splits the user payload into chunks of this size (inner frame). */
    public static final int ZML_CHUNK_SIZE = 3518;
    public static final int OP_CODE_CONTINUED = 0;
    public static final int OP_CODE_FINISHED = 1;

    public static final byte CMD_JS = 0x01;

    private ZeppOsJsMessage() {
    }

    public static final class Frame {
        public final int version;
        public final int type;
        public final int port1;
        public final int port2;
        public final int appId;
        public final int extra;
        public final byte[] body;

        Frame(final int version, final int type, final int port1, final int port2,
              final int appId, final int extra, final byte[] body) {
            this.version = version;
            this.type = type;
            this.port1 = port1;
            this.port2 = port2;
            this.appId = appId;
            this.extra = extra;
            this.body = body;
        }
    }

    /**
     * Inner ZML payload header. This is the 66-byte header carried inside a
     * {@link #TYPE_MESSAGE} frame. The payload is usually UTF-8 JSON.
     */
    public static final class Data {
        public final int traceId;
        public final int parentId;
        public final int spanId;
        public final int seqId;
        public final int totalLength;
        public final int payloadLength;
        public final int payloadType;
        public final int opCode;
        public final int contentType;
        public final int dataType;
        public final byte[] payload;

        Data(final int traceId, final int parentId, final int spanId, final int seqId,
             final int totalLength, final int payloadLength, final int payloadType,
             final int opCode, final int contentType, final int dataType,
             final byte[] payload) {
            this.traceId = traceId;
            this.parentId = parentId;
            this.spanId = spanId;
            this.seqId = seqId;
            this.totalLength = totalLength;
            this.payloadLength = payloadLength;
            this.payloadType = payloadType;
            this.opCode = opCode;
            this.contentType = contentType;
            this.dataType = dataType;
            this.payload = payload;
        }
    }

    public static Data parseData(final byte[] body) {
        if (body == null || body.length < INNER_HEADER_LENGTH) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        final int traceId = buf.getInt();
        final int parentId = buf.getInt();
        final int spanId = buf.getInt();
        final int seqId = buf.getInt();
        final int totalLength = buf.getInt();
        final int payloadLength = buf.getInt();
        final int payloadType = buf.get() & 0xff;
        final int opCode = buf.get() & 0xff;
        for (int i = 0; i < 7; i++) {
            buf.getInt();
        }
        final int contentType = buf.get() & 0xff;
        final int dataType = buf.get() & 0xff;
        buf.getShort();
        buf.getInt();
        buf.getInt();

        if (totalLength < 0 || payloadLength < 0 || payloadLength > body.length - INNER_HEADER_LENGTH) {
            return null;
        }
        final byte[] payload = new byte[payloadLength];
        buf.get(payload);
        return new Data(traceId, parentId, spanId, seqId, totalLength, payloadLength,
                payloadType, opCode, contentType, dataType, payload);
    }

    public static byte[] encodeData(final int traceId, final int spanId, final int seqId,
                                    final int payloadType, final int opCode,
                                    final int contentType, final int dataType,
                                    final byte[] payload) {
        return encodeData(traceId, spanId, seqId, payloadType, opCode, contentType, dataType,
                payload, payload == null ? 0 : payload.length);
    }

    /**
     * Same as {@link #encodeData(int, int, int, int, int, int, int, byte[])}, but with an
     * explicit totalLength, for multi-chunk messages where the total user payload is
     * larger than this chunk.
     */
    public static byte[] encodeData(final int traceId, final int spanId, final int seqId,
                                    final int payloadType, final int opCode,
                                    final int contentType, final int dataType,
                                    final byte[] payload, final int totalLength) {
        final byte[] data = payload == null ? new byte[0] : payload;
        final ByteBuffer buf = ByteBuffer.allocate(INNER_HEADER_LENGTH + data.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(traceId);
        buf.putInt(0);
        buf.putInt(spanId);
        buf.putInt(seqId);
        buf.putInt(totalLength);
        buf.putInt(data.length);
        buf.put((byte) payloadType);
        buf.put((byte) opCode);
        for (int i = 0; i < 7; i++) {
            buf.putInt(0);
        }
        buf.put((byte) contentType);
        buf.put((byte) dataType);
        buf.putShort((short) 0);
        buf.putInt(0);
        buf.putInt(0);
        buf.put(data);
        return buf.array();
    }

    public static Frame parse(final byte[] payload) {
        if (payload == null || payload.length < HEADER_LENGTH || payload[0] != CMD_JS) {
            return null;
        }
        final int bodyLength = payload.length - HEADER_LENGTH;
        if (bodyLength > MAX_BODY_LENGTH) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        buf.get();
        final int version = buf.get() & 0xff;
        final int type = buf.getShort() & 0xffff;
        final int port1 = buf.getShort() & 0xffff;
        final int port2 = buf.getShort() & 0xffff;
        final int appId = buf.getInt();
        final int extra = buf.getInt();
        final byte[] body = new byte[bodyLength];
        buf.get(body);
        return new Frame(version, type, port1, port2, appId, extra, body);
    }

    public static byte[] encodeMessage(final int appId, final int watchPort, final byte[] body) {
        return encode(1, TYPE_MESSAGE, watchPort, PHONE_PORT, appId, 0, body);
    }

    public static byte[] encodeOpenAck(final Frame open) {
        if (open == null || open.type != TYPE_OPEN) {
            return null;
        }
        return encode(open.version, TYPE_OPEN, open.port1, PHONE_PORT, open.appId, open.extra, new byte[0]);
    }

    private static byte[] encode(final int version, final int type, final int port1, final int port2,
                                 final int appId, final int extra, final byte[] body) {
        final byte[] data = body == null ? new byte[0] : body;
        if (data.length > MAX_BODY_LENGTH) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.allocate(HEADER_LENGTH + data.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(CMD_JS);
        buf.put((byte) version);
        buf.putShort((short) type);
        buf.putShort((short) port1);
        buf.putShort((short) port2);
        buf.putInt(appId);
        buf.putInt(extra);
        buf.put(data);
        return buf.array();
    }
}
