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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class ZeppOsJsMessageTest {
    private static final int APP_ID = 0x0031d5d2;

    private static byte[] frame(final int type, final int port1, final int port2, final byte[] body) {
        return ByteBuffer.allocate(ZeppOsJsMessage.HEADER_LENGTH + body.length)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(ZeppOsJsMessage.CMD_JS)
                .put((byte) 1)
                .putShort((short) type)
                .putShort((short) port1)
                .putShort((short) port2)
                .putInt(APP_ID)
                .putInt(0)
                .put(body)
                .array();
    }

    @Test
    public void parseOpenFrame() {
        final ZeppOsJsMessage.Frame parsed = ZeppOsJsMessage.parse(
                frame(ZeppOsJsMessage.TYPE_OPEN, 20, 0, new byte[]{0x01}));

        assertNotNull(parsed);
        assertEquals(1, parsed.version);
        assertEquals(ZeppOsJsMessage.TYPE_OPEN, parsed.type);
        assertEquals(20, parsed.port1);
        assertEquals(0, parsed.port2);
        assertEquals(APP_ID, parsed.appId);
        assertEquals(1, parsed.body.length);
        assertEquals(0x01, parsed.body[0]);
    }

    @Test
    public void encodeOpenAckUsesPhonePort() {
        final ZeppOsJsMessage.Frame open = ZeppOsJsMessage.parse(
                frame(ZeppOsJsMessage.TYPE_OPEN, 20, 0, new byte[]{0x01}));
        assertNotNull(open);

        final ZeppOsJsMessage.Frame ack = ZeppOsJsMessage.parse(
                ZeppOsJsMessage.encodeOpenAck(open));

        assertNotNull(ack);
        assertEquals(ZeppOsJsMessage.TYPE_OPEN, ack.type);
        assertEquals(20, ack.port1);
        assertEquals(ZeppOsJsMessage.PHONE_PORT, ack.port2);
        assertEquals(APP_ID, ack.appId);
        assertEquals(0, ack.body.length);
    }

    @Test
    public void innerPayloadRoundTrip() {
        final byte[] payload = "{\"jsonrpc\":\"hmrpcv1\",\"method\":\"ping\"}"
                .getBytes(StandardCharsets.UTF_8);

        final ZeppOsJsMessage.Data data = ZeppOsJsMessage.parseData(
                ZeppOsJsMessage.encodeData(
                        0x1234,
                        0x5678,
                        1,
                        ZeppOsJsMessage.PAYLOAD_TYPE_RESPONSE,
                        1,
                        ZeppOsJsMessage.CONTENT_TYPE_JSON,
                        ZeppOsJsMessage.CONTENT_TYPE_JSON,
                        payload));

        assertNotNull(data);
        assertEquals(0x1234, data.traceId);
        assertEquals(0x5678, data.spanId);
        assertEquals(1, data.seqId);
        assertEquals(payload.length, data.totalLength);
        assertEquals(payload.length, data.payloadLength);
        assertEquals(ZeppOsJsMessage.PAYLOAD_TYPE_RESPONSE, data.payloadType);
        assertEquals(ZeppOsJsMessage.CONTENT_TYPE_JSON, data.contentType);
        assertArrayEquals(payload, data.payload);
    }

    @Test
    public void messageFrameWrapsInnerPayload() {
        final byte[] inner = ZeppOsJsMessage.encodeData(
                1,
                2,
                0,
                ZeppOsJsMessage.PAYLOAD_TYPE_REQUEST,
                1,
                ZeppOsJsMessage.CONTENT_TYPE_JSON,
                ZeppOsJsMessage.CONTENT_TYPE_JSON,
                new byte[]{'{', '}'});

        final ZeppOsJsMessage.Frame frame = ZeppOsJsMessage.parse(
                ZeppOsJsMessage.encodeMessage(APP_ID, 20, inner));

        assertNotNull(frame);
        assertEquals(ZeppOsJsMessage.TYPE_MESSAGE, frame.type);
        assertEquals(20, frame.port1);
        assertEquals(ZeppOsJsMessage.PHONE_PORT, frame.port2);
        assertEquals(APP_ID, frame.appId);
        assertArrayEquals(inner, frame.body);
    }

    @Test
    public void multiChunkEncodeDataRoundTrip() {
        final byte[] full = new byte[7000];
        for (int i = 0; i < full.length; i++) {
            full[i] = (byte) (i % 251);
        }

        int offset = 0;
        int seqId = 0;
        final java.util.List<ZeppOsJsMessage.Data> chunks = new java.util.ArrayList<>();
        while (offset < full.length) {
            final int chunkLength = Math.min(ZeppOsJsMessage.ZML_CHUNK_SIZE, full.length - offset);
            final boolean finished = offset + chunkLength >= full.length;
            final byte[] inner = ZeppOsJsMessage.encodeData(
                    0x0102,
                    0x0304,
                    seqId,
                    ZeppOsJsMessage.PAYLOAD_TYPE_RESPONSE,
                    finished ? ZeppOsJsMessage.OP_CODE_FINISHED : ZeppOsJsMessage.OP_CODE_CONTINUED,
                    ZeppOsJsMessage.CONTENT_TYPE_JSON,
                    ZeppOsJsMessage.CONTENT_TYPE_JSON,
                    java.util.Arrays.copyOfRange(full, offset, offset + chunkLength),
                    full.length);

            final ZeppOsJsMessage.Data parsed = ZeppOsJsMessage.parseData(inner);
            assertNotNull(parsed);
            assertEquals(0x0102, parsed.traceId);
            assertEquals(seqId, parsed.seqId);
            assertEquals(full.length, parsed.totalLength);
            assertEquals(chunkLength, parsed.payloadLength);
            assertEquals(finished ? ZeppOsJsMessage.OP_CODE_FINISHED : ZeppOsJsMessage.OP_CODE_CONTINUED,
                    parsed.opCode);
            chunks.add(parsed);

            offset += chunkLength;
            seqId++;
        }

        assertEquals(2, chunks.size());

        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();
        byte[] assembled = null;
        for (final ZeppOsJsMessage.Data chunk : chunks) {
            assembled = assembler.add(chunk.seqId, chunk.payload, chunk.totalLength, chunk.opCode);
        }
        assertArrayEquals(full, assembled);
    }

    @Test
    public void rejectsInvalidFrames() {
        assertNull(ZeppOsJsMessage.parse(null));
        assertNull(ZeppOsJsMessage.parse(new byte[]{ZeppOsJsMessage.CMD_JS}));
        assertNull(ZeppOsJsMessage.parseData(null));
        assertNull(ZeppOsJsMessage.parseData(new byte[ZeppOsJsMessage.INNER_HEADER_LENGTH - 1]));
    }
}
