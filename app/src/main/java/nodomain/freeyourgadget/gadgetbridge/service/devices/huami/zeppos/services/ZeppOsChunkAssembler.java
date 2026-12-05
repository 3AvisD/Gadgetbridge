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

import java.util.Map;
import java.util.TreeMap;

/**
 * Reassembles a multi-chunk ZML message (spec §7.3): the sender splits the user
 * payload into chunks, each with a seqId, the total user payload length, and an
 * opCode of {@link ZeppOsJsMessage#OP_CODE_CONTINUED} for all but the last one.
 *
 * The receiver groups the chunks and, when the chunk with
 * {@link ZeppOsJsMessage#OP_CODE_FINISHED} arrives, verifies that the sum of the
 * chunk lengths matches the total length and concatenates them in seqId order.
 */
public final class ZeppOsChunkAssembler {
    public static final int DEFAULT_MAX_BYTES = 512 * 1024;
    public static final int MAX_CHUNKS = 4096;

    private final int maxBytes;
    private final Map<Integer, byte[]> chunks = new TreeMap<>();
    private int totalLength = -1;
    private int buffered = 0;
    private boolean failed;

    public ZeppOsChunkAssembler() {
        this(DEFAULT_MAX_BYTES);
    }

    public ZeppOsChunkAssembler(final int maxBytes) {
        this.maxBytes = maxBytes;
    }

    public boolean isFailed() {
        return failed;
    }

    /**
     * Feeds one chunk into the assembler.
     *
     * @return the reassembled payload when the message is complete and valid,
     * null if the message is not complete yet or is invalid ({@link #isFailed()}).
     */
    public byte[] add(final int seqId, final byte[] payload, final int totalLength, final int opCode) {
        failed = false;
        if (totalLength < 0 || totalLength > maxBytes) {
            return fail("totalLength=" + totalLength + " out of range");
        }
        if (this.totalLength < 0) {
            this.totalLength = totalLength;
        } else if (this.totalLength != totalLength) {
            return fail("totalLength mismatch " + this.totalLength + " != " + totalLength);
        }
        final int chunkLength = payload == null ? 0 : payload.length;
        if (buffered + chunkLength > this.totalLength) {
            return fail("chunks exceed totalLength " + this.totalLength);
        }
        if (chunkLength == 0 && opCode != ZeppOsJsMessage.OP_CODE_FINISHED) {
            return fail("empty non-terminal chunk");
        }
        if (!chunks.containsKey(seqId) && chunks.size() >= MAX_CHUNKS) {
            return fail("too many chunks");
        }
        if (chunks.put(seqId, payload == null ? new byte[0] : payload) != null) {
            return fail("duplicate seqId " + seqId);
        }
        buffered += chunkLength;

        if (opCode != ZeppOsJsMessage.OP_CODE_FINISHED) {
            return null;
        }
        if (buffered != this.totalLength) {
            return fail("incomplete message: buffered " + buffered + " != totalLength " + this.totalLength);
        }
        if (chunks.isEmpty()) {
            return new byte[0];
        }
        final byte[] assembled = new byte[buffered];
        int offset = 0;
        for (final byte[] chunk : chunks.values()) {
            System.arraycopy(chunk, 0, assembled, offset, chunk.length);
            offset += chunk.length;
        }
        return assembled;
    }

    private byte[] fail(final String reason) {
        failed = true;
        chunks.clear();
        buffered = 0;
        totalLength = -1;
        return null;
    }
}
