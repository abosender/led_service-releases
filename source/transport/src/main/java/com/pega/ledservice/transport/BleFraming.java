package com.pega.ledservice.transport;

import java.util.ArrayList;
import java.util.List;

/**
 * Frame v1 packet layout for the BLE GATT link, split out of {@link BleTransport}.
 *
 * A request is UTF-8 JSON cut into frames of a 6-byte header plus
 * {@code min(mtu - 3, 512) - 6} payload bytes (506 at MTU 517, 14 at MTU 23).
 * Splitting happens on byte boundaries, so a multi-byte character may straddle
 * frames; only the reassembled message is decoded.
 *
 * Reassembly needs the GATT callback queue and its timeouts, so it stays in
 * {@link BleTransport}; this class only owns the wire constants and the splitter
 * that the two sides share.
 */
final class BleFraming {

    /** Frame header size; payload follows directly. */
    static final int HEADER_BYTES = 6;
    static final int VERSION = 0x01;
    /** Frame cap independent of the negotiated MTU (even MTU 517 stays at 512). */
    static final int MAX_FRAME_BYTES = 512;
    static final int DEFAULT_MTU = 23;

    static final int FLAG_START = 0x01;
    static final int FLAG_END = 0x02;

    private BleFraming() {
    }

    /** Splits {@code body} into frame v1 packets for {@code requestId} at {@code mtu}. */
    static List<byte[]> frames(byte[] body, int requestId, int mtu) {
        int payload = payloadBytes(mtu);
        List<byte[]> frames = new ArrayList<>();
        int offset = 0;
        int sequence = 0;
        while (offset < body.length) {
            int size = Math.min(payload, body.length - offset);
            boolean last = offset + size >= body.length;
            byte[] frame = new byte[HEADER_BYTES + size];
            frame[0] = (byte) VERSION;
            frame[1] = (byte) ((sequence == 0 ? FLAG_START : 0) | (last ? FLAG_END : 0));
            frame[2] = (byte) (requestId & 0xFF);
            frame[3] = (byte) ((requestId >>> 8) & 0xFF);
            frame[4] = (byte) (sequence & 0xFF);
            frame[5] = (byte) ((sequence >>> 8) & 0xFF);
            System.arraycopy(body, offset, frame, HEADER_BYTES, size);
            frames.add(frame);
            offset += size;
            sequence++;
        }
        return frames;
    }

    /** Payload bytes that fit one frame at {@code mtu}. */
    static int payloadBytes(int mtu) {
        return Math.min(Math.max(mtu, DEFAULT_MTU) - 3, MAX_FRAME_BYTES) - HEADER_BYTES;
    }

    /** Little-endian unsigned 16-bit value at {@code offset}. */
    static int u16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }
}
