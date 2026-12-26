package com.example.cleanrecovery.experiment.jpeg;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Validates the JPEG marker stream without materialising a frame or decoding pixels.
 * One read block and one marker payload are reused for all images in the container.
 * Offsets are absolute and the end is exclusive.
 */
final class JpegStreamReader {
    private final RandomAccessFile file;
    private final byte[] memory;
    private final long size;
    private final JpegBlobCarver.Progress progress;
    private final byte[] block;
    private final byte[] segment;
    private final MessageDigest digest;
    private long base;
    private int index;
    private int limit;
    private static final int HISTORY = JpegCarveLimits.READ_CHUNK_BYTES + 8;
    private static final int MAX_REPLAYS_PER_PAGE = 8;
    private long stop;
    private long replayPage = -1;
    private int replays;
    private boolean limitReported;
    private boolean cancelled;
    private final int[] components = new int[256];
    private int frameComponents;
    private int scannedComponents;
    private int acComponents;
    private int maxHorizontal, maxVertical;
    private final int[] sampling = new int[256];
    private long minimumEntropyBytes;
    private boolean progressive;
    private int quantizationTables;
    private int dcTables;
    private int acTables;
    private boolean restartEnabled;
    long start;
    int width;
    int height;
    String sha256;

    JpegStreamReader(RandomAccessFile file, byte[] memory, long size, JpegBlobCarver.Progress progress) {
        this.file = file;
        this.memory = memory;
        this.size = size;
        // Retain the previous marker-sized span. A false 65535-byte APP length
        // must not trigger a second physical read of every enclosed SOI.
        block = new byte[(int) Math.min(size, HISTORY + JpegCarveLimits.READ_CHUNK_BYTES)];
        segment = new byte[(int) Math.min(size, 65533)];
        this.progress = progress;
        this.stop = size;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    boolean nextImage() throws IOException {
        while (!cancelled && position() < size) {
            if (!skipToPrefix()) return false;
            int marker;
            do { marker = next(); } while (marker == 0xff);
            if (marker != 0xd8) continue;
            if (isCancelled()) return false;
            start = position() - 2;
            long page = start / JpegCarveLimits.READ_CHUNK_BYTES;
            if (page != replayPage) {
                replayPage = page;
                replays = 0;
            }
            // Limit speculative reads only after repeated *physical* rewinds in
            // this page. An unread later page always receives its full budget.
            long allowance = replays < MAX_REPLAYS_PER_PAGE
                    ? JpegCarveLimits.MAX_CANDIDATE_BYTES : HISTORY;
            stop = Math.min(size, start + allowance);
            if (parseFrame()) {
                if (isCancelled()) return false;
                long end = position();
                stop = size;
                if (!hashRange(start, end)) return false;
                return true;
            }
            if (cancelled) return false;
            if (position() == stop && stop < size) reportLimit();
            stop = size;
            if (start + 2 < base) replays++;
            seek(start + 2);
        }
        return false;
    }

    private void reportLimit() {
        if (!limitReported && progress != null) {
            limitReported = true;
            progress.onLimitReached();
        }
    }

    private void seek(long offset) {
        if (offset >= base && offset <= base + limit) {
            index = (int) (offset - base);
        } else {
            base = offset;
            index = limit = 0;
        }
    }

    private boolean hashRange(long from, long end) throws IOException {
        // Hash only accepted ranges. Malformed overlapping headers cannot
        // force repeated digest work over the same APP payload.
        seek(from);
        digest.reset();
        while (position() < end) {
            if (index == limit && !refill()) return false;
            int n = (int) Math.min(limit - index, end - position());
            digest.update(block, index, n);
            index += n;
        }
        sha256 = hex(digest.digest());
        return !isCancelled();
    }

    private boolean parseFrame() throws IOException {
        width = height = 0;
        quantizationTables = dcTables = acTables = 0;
        scannedComponents = acComponents = frameComponents = 0;
        restartEnabled = false;
        boolean scan = false;
        int restartIndex = 0;
        long entropyStart = 0, scanStart = 0;
        while (position() < stop) {
            long prefix;
            if (scan) {
                if (!skipToPrefix()) return false;
                prefix = position() - 1;
            } else {
                if (next() != 0xff) return false;
                prefix = position() - 1;
            }
            int marker;
            do { marker = next(); } while (marker == 0xff);
            if (marker < 0 || marker == 0xd8) return false;
            if (scan && marker == 0) continue; // FF 00 is a stuffed entropy byte.
            if (scan && prefix == entropyStart) return false;
            if (marker >= 0xd0 && marker <= 0xd7) {
                if (!scan || !restartEnabled || marker != 0xd0 + restartIndex) return false;
                restartIndex = (restartIndex + 1) & 7;
                entropyStart = position();
                continue;
            }
            if (scan && prefix - scanStart < minimumEntropyBytes) return false;
            scan = false;
            if (marker == 0xd9) {
                return frameComponents != 0 && scannedComponents == (1 << frameComponents) - 1
                        && acComponents == scannedComponents;
            }
            int hi = next(), lo = next();
            if (hi < 0 || lo < 0) return false;
            int length = (hi << 8 | lo) - 2;
            if (length < 0 || position() + length > size) return false;
            if (position() + length > stop) {
                reportLimit();
                return false;
            }
            boolean metadata = marker == 0xfe || (marker >= 0xe0 && marker <= 0xef);
            if (!readSegment(length, metadata)) return false;
            switch (marker) {
                case 0xc0:
                case 0xc1:
                case 0xc2:
                    if (!frameHeader(marker, length)) return false;
                    break;
                case 0xdb:
                    if (!quantization(length)) return false;
                    break;
                case 0xc4:
                    if (!huffman(length)) return false;
                    break;
                case 0xdd:
                    if (length != 2) return false;
                    restartEnabled = word(0) != 0;
                    break;
                case 0xda:
                    if (!scanHeader(length)) return false;
                    restartIndex = 0;
                    scanStart = entropyStart = position();
                    scan = true;
                    break;
                default:
                    if (marker != 0xfe && (marker < 0xe0 || marker > 0xef)) return false;
            }
        }
        return false;
    }

    private boolean frameHeader(int marker, int length) {
        if (frameComponents != 0 || length < 9 || u(0) != 8) return false;
        progressive = marker == 0xc2;
        height = word(1);
        width = word(3);
        frameComponents = u(5);
        if (width == 0 || height == 0 || frameComponents < 1 || frameComponents > 4
                || length != 6 + frameComponents * 3) return false;
        Arrays.fill(components, 0);
        maxHorizontal = maxVertical = 0;
        for (int i = 0; i < frameComponents; i++) {
            int k = 6 + 3 * i;
            int id = u(k), sampling = u(k + 1), table = u(k + 2);
            if (components[id] != 0 || table > 3 || (sampling & 15) < 1 || (sampling & 15) > 4
                    || (sampling >> 4) < 1 || (sampling >> 4) > 4) return false;
            components[id] = (1 << i) | (table << 4);
            this.sampling[id] = sampling;
            maxHorizontal = Math.max(maxHorizontal, sampling >> 4);
            maxVertical = Math.max(maxVertical, sampling & 15);
        }
        return true;
    }

    private boolean scanHeader(int length) {
        if (length < 6 || u(0) == 0 || u(0) > frameComponents || length != 4 + u(0) * 2) return false;
        int first = u(length - 3), last = u(length - 2), refinement = u(length - 1);
        if (progressive) {
            if (first > last || last > 63 || (first == 0 ? last != 0 : u(0) != 1)
                    || (refinement >> 4) > 13 || (refinement & 15) > 13) return false;
        } else if (first != 0 || last != 63 || refinement != 0) return false;
        int selected = 0;
        long blocks = 0;
        for (int i = 0; i < u(0); i++) {
            int component = components[u(1 + 2 * i)];
            int bit = component & 15;
            if (bit == 0 || (selected & bit) != 0 || (quantizationTables & (1 << (component >> 4))) == 0) {
                return false;
            }
            int factor = sampling[u(1 + 2 * i)];
            int h = factor >> 4, v = factor & 15;
            int dx = maxHorizontal * 8, dy = maxVertical * 8;
            blocks += u(0) == 1
                    ? (long) ((width * h + dx - 1) / dx) * ((height * v + dy - 1) / dy)
                    : (long) ((width + dx - 1) / dx) * ((height + dy - 1) / dy) * h * v;
            int tables = u(2 + 2 * i);
            if (first == 0 && (refinement >> 4) == 0 && (dcTables & (1 << (tables >> 4))) == 0) return false;
            if (last != 0 && (acTables & (1 << (tables & 15))) == 0) return false;
            selected |= bit;
        }
        // A sequential block needs at least one DC and one AC code bit. Progressive
        // AC runs can span multiple blocks, so apply the bound only to DC passes.
        minimumEntropyBytes = first != 0 ? 1 : (blocks * (progressive ? 1 : 2) + 7) / 8;
        if (last > 0) acComponents |= selected;
        if (first == 0 && (refinement >> 4) == 0) {
            if ((scannedComponents & selected) != 0) return false;
            scannedComponents |= selected;
        } else if ((scannedComponents & selected) != selected) return false;
        return true;
    }

    private boolean quantization(int length) {
        for (int i = 0; i < length;) {
            int spec = u(i++), id = spec & 15, bytes = 1 + (spec >> 4);
            if (id > 3 || bytes > 2 || i + 64 * bytes > length) return false;
            for (int k = 0; k < 64; k++, i += bytes) {
                if ((bytes == 1 ? u(i) : word(i)) == 0) return false;
            }
            quantizationTables |= 1 << id;
        }
        return length > 0;
    }

    private boolean huffman(int length) {
        for (int i = 0; i < length;) {
            if (i + 17 > length) return false;
            int spec = u(i++), id = spec & 15;
            if (id > 3 || spec > 0x13) return false;
            int free = 1, symbols = 0;
            for (int k = 0; k < 16; k++) {
                int count = u(i++);
                free = free * 2 - count;
                if (free <= 0) return false;
                symbols += count;
            }
            if (symbols == 0 || symbols > 256 || i + symbols > length) return false;
            i += symbols;
            if ((spec & 0x10) == 0) dcTables |= 1 << id;
            else acTables |= 1 << id;
        }
        return length > 0;
    }

    private int u(int index) { return segment[index] & 255; }
    private int word(int index) { return u(index) << 8 | u(index + 1); }

    long position() { return base + index; }
    boolean hasRemaining() { return position() < size; }

    private boolean isCancelled() {
        cancelled |= Thread.currentThread().isInterrupted() || (progress != null && progress.isCancelled());
        return cancelled;
    }

    private int next() throws IOException {
        if (position() >= stop || (index == limit && !refill())) return -1;
        return block[index++] & 255;
    }

    private boolean skipToPrefix() throws IOException {
        while (position() < stop) {
            if (index == limit && !refill()) return false;
            int end = (int) Math.min(limit, stop - base);
            while (index < end) {
                if (block[index++] == (byte) 0xff) return true;
            }
        }
        return false;
    }

    private boolean readSegment(int length, boolean metadata) throws IOException {
        for (int written = 0; written < length;) {
            if (index == limit && !refill()) return false;
            int n = Math.min(length - written, limit - index);
            if (!metadata) System.arraycopy(block, index, segment, written, n);
            written += n;
            index += n;
        }
        return true;
    }

    private boolean refill() throws IOException {
        if (isCancelled()) return false;
        int retained = Math.min(index, HISTORY);
        if (retained > 0) System.arraycopy(block, index - retained, block, 0, retained);
        base += index - retained;
        index = retained;
        int n = (int) Math.min(Math.min(JpegCarveLimits.READ_CHUNK_BYTES, block.length - index),
                size - position());
        if (n <= 0) throw new EOFException("container_changed");
        limit = index + n;
        if (memory != null) {
            System.arraycopy(memory, (int) position(), block, index, n);
        } else {
            if (file.getFilePointer() != position()) file.seek(position());
            file.readFully(block, index, n);
        }
        return true;
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(64);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >>> 4) & 15, 16));
            out.append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }
}
