package com.example.cleanrecovery.recovery;

import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public final class Fat32DeletedFilesTest {
    private static final int SECTOR = 512, RESERVED = 32, FAT = 512, DATA = RESERVED + FAT * 2;
    private static final int EOC = 0x0fffffff;

    /** Sparse, synthetic partition. Relative reads and every mutating channel method fail the test. */
    private static final class Image extends FileChannel {
        final ByteBuffer bytes = ByteBuffer.allocate((DATA + 32) * SECTOR).order(ByteOrder.LITTLE_ENDIAN);
        long size = (DATA + 65525L) * SECTOR;

        Image() {
            bytes.put(0, (byte) 0xeb).put(1, (byte) 0x58).put(2, (byte) 0x90);
            bytes.putShort(11, (short) SECTOR).put(13, (byte) 1).putShort(14, (short) RESERVED);
            bytes.put(16, (byte) 2).put(21, (byte) 0xf8).putInt(32, (int) (size / SECTOR));
            bytes.putInt(36, FAT).putInt(44, 2).putShort(510, (short) 0xaa55);
            fat(0, 0x0ffffff8);
            fat(1, EOC);
            fat(2, EOC);
        }

        int offset(int cluster) { return (DATA + cluster - 2) * SECTOR; }

        void fat(int cluster, int value) {
            bytes.putInt(RESERVED * SECTOR + 4 * cluster, value);
            bytes.putInt((RESERVED + FAT) * SECTOR + 4 * cluster, value);
        }

        void record(int dir, int slot, String name, int attr, int cluster, long size) {
            int at = offset(dir) + slot * 32;
            assertEquals(11, name.length());
            for (int i = 0; i < 11; i++) bytes.put(at + i, (byte) name.charAt(i));
            bytes.put(at + 11, (byte) attr).putShort(at + 20, (short) (cluster >>> 16));
            bytes.putShort(at + 26, (short) cluster).putInt(at + 28, (int) size);
        }

        void deleted(int dir, int slot, int cluster, String extension, byte[] body) {
            record(dir, slot, "\u00e5AMPLE  " + extension, 0x20, cluster, body.length);
            System.arraycopy(body, 0, bytes.array(), offset(cluster), body.length);
        }

        @Override public int read(ByteBuffer dst, long pos) {
            if (pos >= size) return -1;
            int n = (int) Math.min(Math.min(dst.remaining(), size - pos), 137);
            for (int i = 0; i < n; i++) dst.put(pos + i < bytes.capacity() ? bytes.get((int) pos + i) : 0);
            return n;
        }
        @Override public long size() { return size; }
        @Override public long position() { return 73; }
        @Override protected void implCloseChannel() { }
        @Override public FileChannel position(long p) { throw new AssertionError(); }
        @Override public int read(ByteBuffer b) { throw new AssertionError(); }
        @Override public long read(ByteBuffer[] b, int off, int len) { throw new AssertionError(); }
        @Override public int write(ByteBuffer b) { throw new AssertionError(); }
        @Override public int write(ByteBuffer b, long p) { throw new AssertionError(); }
        @Override public long write(ByteBuffer[] b, int off, int len) { throw new AssertionError(); }
        @Override public FileChannel truncate(long s) { throw new AssertionError(); }
        @Override public void force(boolean metadata) { throw new AssertionError(); }
        @Override public long transferTo(long p, long n, WritableByteChannel c) { throw new AssertionError(); }
        @Override public long transferFrom(ReadableByteChannel c, long p, long n) { throw new AssertionError(); }
        @Override public MappedByteBuffer map(MapMode m, long p, long n) { throw new AssertionError(); }
        @Override public FileLock lock(long p, long n, boolean shared) { throw new AssertionError(); }
        @Override public FileLock tryLock(long p, long n, boolean shared) { throw new AssertionError(); }
    }

    private static final class Result implements Fat32DeletedFiles.Callback {
        final List<Fat32DeletedFiles.Entry> items = new ArrayList<>();
        int directories, slots;
        boolean cancelOnProgress;

        @Override public boolean cancelled() { return cancelOnProgress && directories > 0; }
        @Override public void found(Fat32DeletedFiles.Entry entry) { items.add(entry); }
        @Override public void progress(int directories, int entries) {
            this.directories = directories;
            this.slots = entries;
        }
    }

    private static byte[] hex(String s) {
        byte[] bytes = new byte[s.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return bytes;
    }

    // Deliberately small format envelopes, not rendered media.
    private static final byte[] JPG = hex("ffd8ffc0000b080001000101011100ffda0008010100003f003fffd9");
    private static final byte[] PNG = hex("89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
            + "0000000b49444154789c6360000200000500017a5eab3f0000000049454e44ae426082");
    private static final byte[] MP4 = hex("000000106674797069736f6d00000000"
            + "000000386d6f6f76000000307472616b000000286d646961"
            + "0000002068646c72" + "0000000000000000" + "76696465" + "000000000000000000000000"
            + "000000096d64617401");

    private static byte[] pdf() {
        byte[] body = new byte[700];
        Arrays.fill(body, (byte) ' ');
        byte[] header = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        byte[] tail = "xref\n0 1\n0000000000 65535 f\ntrailer\n<< /Size 1 >>\nstartxref\n629\n%%EOF\r\n"
                .getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(header, 0, body, 0, header.length);
        System.arraycopy(tail, 0, body, body.length - tail.length, tail.length);
        return body;
    }

    @Test public void scansReachableFoldersAndPreservesCallerOwnership() throws Exception {
        try (Image image = new Image()) {
            image.record(2, 0, "DCIM       ", 16, 3, 0);
            image.fat(3, EOC);
            image.deleted(2, 1, 4, "JPG", JPG);
            image.deleted(2, 2, 5, "PNG", PNG);
            image.deleted(3, 0, 6, "MP4", MP4);
            image.deleted(3, 1, 7, "PDF", pdf());
            byte[] before = image.bytes.array().clone();
            Result result = new Result();
            assertEquals(4, Fat32DeletedFiles.scan(image, result));
            assertEquals(2, result.directories);
            assertEquals(5, result.slots);
            assertEquals(RecoveryType.IMAGE, result.items.get(0).type);
            assertTrue(result.items.get(1).name.endsWith(".png"));
            assertEquals(RecoveryType.VIDEO, result.items.get(2).type);
            assertEquals(RecoveryType.DOCUMENT, result.items.get(3).type);
            assertEquals(image.offset(7), result.items.get(3).offset);
            assertEquals(700L, result.items.get(3).length);
            assertTrue(image.isOpen());
            assertEquals(73, image.position());
            assertArrayEquals(before, image.bytes.array());
        }
    }

    @Test public void excludesOccupiedAndOverlappingClaimsEvenWhenEncounteredLater() throws Exception {
        try (Image image = new Image()) {
            image.deleted(2, 0, 4, "PDF", pdf());
            image.bytes.putInt((RESERVED + FAT) * SECTOR + 5 * 4, EOC); // second cluster in one copy
            image.deleted(2, 1, 6, "JPG", JPG);
            image.fat(6, EOC);
            image.deleted(2, 2, 7, "JPG", JPG);
            image.deleted(2, 3, 7, "JPG", JPG);
            image.deleted(2, 4, 8, "PNG", PNG);
            image.record(2, 5, "LIVE    PNG", 0x20, 8, PNG.length); // broken FAT, but a live owner
            image.deleted(2, 6, 9, "JPG", JPG);
            image.fat(10, 9);
            image.record(2, 7, "OTHER   BIN", 0x20, 10, 600);
            image.deleted(2, 8, 11, "JPG", JPG);
            Result result = new Result();
            assertEquals(1, Fat32DeletedFiles.scan(image, result));
            assertEquals(image.offset(11), result.items.get(0).offset);
        }
    }

    @Test public void followsLiveChainPastDeclaredLengthAndRejectsCycles() throws Exception {
        try (Image image = new Image()) {
            image.deleted(2, 0, 6, "JPG", JPG);
            image.record(2, 1, "LIVE    BIN", 0x20, 4, 512);
            image.fat(4, 5);
            image.fat(5, 6);
            image.fat(6, 0); // Free marker, but still reachable through the overlong live chain.
            image.deleted(2, 2, 7, "PNG", PNG);
            Result found = new Result();
            assertEquals(1, Fat32DeletedFiles.scan(image, found));
            assertEquals(image.offset(7), found.items.get(0).offset);

            image.fat(6, 5); // Cycle begins after the declared last cluster.
            Result rejected = new Result();
            assertThrows(IOException.class, () -> Fat32DeletedFiles.scan(image, rejected));
            assertTrue(rejected.items.isEmpty());
            assertTrue(image.isOpen());
        }
    }

    @Test public void rejectsDamagedBoundariesUnsafeNamesAndNonFileRecords() throws Exception {
        try (Image image = new Image()) {
            image.deleted(2, 0, 4, "JPG", Arrays.copyOf(JPG, JPG.length - 1));
            image.deleted(2, 1, 5, "PNG", Arrays.copyOf(PNG, PNG.length - 1));
            image.deleted(2, 2, 6, "MP4", Arrays.copyOf(MP4, MP4.length - 1));
            image.deleted(2, 3, 7, "PDF", Arrays.copyOf(pdf(), 696));
            image.deleted(2, 4, 9, "JPG", PNG);
            image.deleted(2, 5, 10, "JPG", JPG);
            image.bytes.put(image.offset(2) + 5 * 32 + 1, (byte) '/');
            image.deleted(2, 6, 11, "PNG", PNG);
            image.bytes.put(image.offset(2) + 6 * 32 + 11, (byte) 16);
            image.record(2, 7, "\u00e5ARGE   MP4", 0x20, 12, 0xffffffffL);
            byte[] audio = MP4.clone();
            audio[56] = 's'; // no video track
            image.deleted(2, 8, 13, "MP4", audio);
            byte[] damagedPdf = pdf();
            damagedPdf[629] = '!';
            image.deleted(2, 9, 14, "PDF", damagedPdf);
            image.deleted(2, 11, 16, "JPG", JPG); // after end marker
            assertEquals(0, Fat32DeletedFiles.scan(image, new Result()));
        }
    }

    @Test public void refusesDamagedGeometryCyclesAndCancellationBeforePublishing() throws Exception {
        try (Image image = new Image()) {
            image.deleted(2, 0, 4, "JPG", JPG);
            Result result = new Result();
            image.size--;
            assertThrows(IOException.class, () -> Fat32DeletedFiles.scan(image, result));
            image.size++;
            image.bytes.put(13, (byte) 3);
            assertThrows(IOException.class, () -> Fat32DeletedFiles.scan(image, result));
            image.bytes.put(13, (byte) 1);
            image.fat(2, 2);
            assertThrows(IOException.class, () -> Fat32DeletedFiles.scan(image, result));
            image.fat(2, EOC);
            result.cancelOnProgress = true;
            assertThrows(InterruptedIOException.class, () -> Fat32DeletedFiles.scan(image, result));
            assertTrue(result.items.isEmpty());
            assertTrue(image.isOpen());
        }
    }
}
