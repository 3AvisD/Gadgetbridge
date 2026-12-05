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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class ZeppOsChunkAssemblerTest {
    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void singleChunkIsAssembledImmediately() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();
        final byte[] payload = bytes("{\"jsonrpc\":\"hmrpcv1\",\"method\":\"ping\"}");

        final byte[] assembled = assembler.add(0, payload, payload.length, ZeppOsJsMessage.OP_CODE_FINISHED);

        assertArrayEquals(payload, assembled);
        assertFalse(assembler.isFailed());
    }

    @Test
    public void multiChunkIsReassembledInSeqIdOrder() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();
        final byte[] payload = bytes("{\"jsonrpc\":\"hmrpcv1\",\"method\":\"settings.write\",\"params\":{\"key\":\"cp_mode\",\"value\":\"demo\"}}");

        final int chunkSize = 32;
        final int chunks = (payload.length + chunkSize - 1) / chunkSize;

        for (int i = 0; i < chunks - 1; i++) {
            final byte[] chunk = Arrays.copyOfRange(payload, i * chunkSize, (i + 1) * chunkSize);
            assertNull(assembler.add(i, chunk, payload.length, ZeppOsJsMessage.OP_CODE_CONTINUED));
            assertFalse(assembler.isFailed());
        }
        final byte[] last = Arrays.copyOfRange(payload, (chunks - 1) * chunkSize, payload.length);
        final byte[] assembled = assembler.add(chunks - 1, last, payload.length, ZeppOsJsMessage.OP_CODE_FINISHED);

        assertArrayEquals(payload, assembled);
    }

    @Test
    public void outOfOrderChunksAreReassembledInSeqIdOrder() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();
        final byte[] first = bytes("AAAA");
        final byte[] second = bytes("BBBB");
        final byte[] third = bytes("CCCC");

        assertNull(assembler.add(2, third, 12, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertNull(assembler.add(0, first, 12, ZeppOsJsMessage.OP_CODE_CONTINUED));
        final byte[] assembled = assembler.add(1, second, 12, ZeppOsJsMessage.OP_CODE_FINISHED);

        assertArrayEquals(bytes("AAAABBBBCCCC"), assembled);
    }

    @Test
    public void totalLengthMismatchFails() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();

        assertNull(assembler.add(0, bytes("AAAA"), 8, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertNull(assembler.add(1, bytes("BBBB"), 12, ZeppOsJsMessage.OP_CODE_CONTINUED));

        assertTrue(assembler.isFailed());
    }

    @Test
    public void duplicateSeqIdFails() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();

        assertNull(assembler.add(0, bytes("AAAA"), 8, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertNull(assembler.add(0, bytes("BBBB"), 8, ZeppOsJsMessage.OP_CODE_CONTINUED));

        assertTrue(assembler.isFailed());
    }

    @Test
    public void missingChunkOnFinishFails() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();

        // only seqId 1 arrives, then the finished chunk for seqId 2
        assertNull(assembler.add(1, bytes("BBBB"), 12, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertNull(assembler.add(2, bytes("CCCC"), 12, ZeppOsJsMessage.OP_CODE_FINISHED));

        assertTrue(assembler.isFailed());
    }

    @Test
    public void oversizedTotalLengthFails() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler(64);

        assertNull(assembler.add(0, bytes("AAAA"), 128, ZeppOsJsMessage.OP_CODE_CONTINUED));

        assertTrue(assembler.isFailed());
    }

    @Test
    public void failedAssemblerRecovers() {
        final ZeppOsChunkAssembler assembler = new ZeppOsChunkAssembler();

        assertNull(assembler.add(0, bytes("AAAA"), 8, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertNull(assembler.add(1, bytes("BBBB"), 12, ZeppOsJsMessage.OP_CODE_CONTINUED));
        assertTrue(assembler.isFailed());

        final byte[] payload = bytes("fresh");
        final byte[] assembled = assembler.add(0, payload, payload.length, ZeppOsJsMessage.OP_CODE_FINISHED);
        assertArrayEquals(payload, assembled);
        assertFalse(assembler.isFailed());
    }

    @Test
    public void zmlChunkSizeIsNotLargerThanFrameLimit() {
        // outer frame 3600 = 16 header + 3584 body; inner = 66 header + payload
        assertEquals(3518, ZeppOsJsMessage.ZML_CHUNK_SIZE);
        assertTrue(ZeppOsJsMessage.INNER_HEADER_LENGTH + ZeppOsJsMessage.ZML_CHUNK_SIZE <= 3584);
    }
}
