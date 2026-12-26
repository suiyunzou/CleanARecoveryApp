package com.example.cleanrecovery.recovery;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Reads a FAT32 partition starting at byte zero. A deleted short entry has lost its first
 * name byte and its FAT chain. A free, contiguous range is a hypothesis, never provenance.
 * No partition discovery, writes, carving of unrelated free space or deleted-directory descent.
 */
public final class Fat32DeletedFiles {
    public interface Callback {
        boolean cancelled();
        void found(Entry entry) throws IOException;
        void progress(int directories, int entries);
    }

    public static final class Entry {
        public final long offset, length;
        public final String name;
        public final RecoveryType type;

        private Entry(long offset, long length, String name, RecoveryType type) {
            this.offset = offset;
            this.length = length;
            this.name = name;
            this.type = type;
        }
    }

    private static final int MAX_DIRECTORIES = 8192;
    private static final int MAX_SLOTS = 500_000;
    private static final int MAX_CLAIMS = 32_768;
    private static final int MAX_RESULTS = 4096;
    private static final int MASK = 0x0fffffff;
    private static final int EOC = 0x0ffffff8;

    private final FileChannel image;
    private final Callback callback;
    private final ArrayDeque<Integer> pending = new ArrayDeque<>();
    private final Set<Integer> directoryClusters = new HashSet<>();
    private final List<Claim> claims = new ArrayList<>();
    private final ByteBuffer scratch = ByteBuffer.allocate(512);
    private final ByteBuffer[] fatPages = {little(4096), little(4096)};
    private final long[] cached = {-1, -1};
    private long imageBytes, fatStart, fatBytes, dataStart;
    private int clusterBytes, lastCluster, copies;
    private int directories, slots, reads, fatLookups;
    private long bytesRead;

    private Fat32DeletedFiles(FileChannel image, Callback callback) {
        this.image = image;
        this.callback = callback;
    }

    /** Absolute reads preserve the caller's position. The caller owns the channel. */
    public static int scan(FileChannel image, Callback callback) throws IOException {
        Fat32DeletedFiles scanner = new Fat32DeletedFiles(image, callback);
        try {
            return scanner.scanPartition();
        } catch (NonReadableChannelException error) {
            throw new IOException("无法读取分区镜像", error);
        }
    }

    private int scanPartition() throws IOException {
        checkCancelled();
        imageBytes = image.size();
        readBoot();
        ByteBuffer directory = little(clusterBytes);
        while (!pending.isEmpty()) {
            checkCancelled();
            directories++;
            readDirectory(pending.removeFirst(), directory);
            if ((directories & 15) == 0) callback.progress(directories, slots);
        }
        callback.progress(directories, slots);
        checkCancelled();

        // Reject every participant in an overlap, including the first record encountered.
        // Collect all directory evidence before delivering any range to the caller.
        claims.sort((a, b) -> Integer.compare(a.start, b.start));
        List<Entry> results = new ArrayList<>();
        int coveredUntil = 0;
        for (int i = 0; i < claims.size(); i++) {
            checkCancelled();
            Claim c = claims.get(i);
            boolean overlap = c.start < coveredUntil || (i + 1 < claims.size() && claims.get(i + 1).start < c.end);
            coveredUntil = Math.max(coveredUntil, c.end);
            if (overlap || c.entry == null || !free(c.start, c.end) || !matches(c.entry)) continue;
            if (results.size() >= MAX_RESULTS) throw limit("可读候选数量");
            results.add(c.entry);
        }
        if (image.size() != imageBytes) throw new IOException("扫描期间镜像长度发生变化");
        for (Entry entry : results) {
            checkCancelled();
            callback.found(entry);
        }
        checkCancelled();
        return results.size();
    }

    private void readBoot() throws IOException {
        ByteBuffer boot = little(512);
        read(0, boot, 512);
        int bps = u16(boot, 11), spc = u8(boot, 13), reserved = u16(boot, 14);
        copies = u8(boot, 16);
        int media = u8(boot, 21), flags = u16(boot, 40);
        long sectors = u32(boot, 32), fatSectors = u32(boot, 36);
        int root = boot.getInt(44);
        boolean jump = u8(boot, 0) == 0xe9 || (u8(boot, 0) == 0xeb && u8(boot, 2) == 0x90);
        if (!jump || u16(boot, 510) != 0xaa55 || bps < 512 || bps > 4096 || (bps & (bps - 1)) != 0
                || spc == 0 || spc > 128 || (spc & (spc - 1)) != 0 || bps * spc > 65536
                || reserved == 0 || (copies != 1 && copies != 2) || fatSectors == 0
                || u16(boot, 17) != 0 || u16(boot, 19) != 0 || u16(boot, 22) != 0
                || u16(boot, 42) != 0 || (media != 0xf0 && media < 0xf8)
                || (flags & 0xff70) != 0 || ((flags & 0x80) != 0 && (flags & 15) >= copies)) {
            throw new IOException("请选择从分区引导扇区开始的 FAT32 镜像");
        }
        long firstData = reserved + copies * fatSectors;
        long count = (sectors - firstData) / spc;
        fatStart = (long) reserved * bps;
        fatBytes = fatSectors * bps;
        clusterBytes = spc * bps;
        dataStart = firstData * bps;
        if (count < 65525 || count + 1 >= 0x0ffffff0 || (count + 2) * 4 > fatBytes
                || sectors * bps > imageBytes) throw new IOException("FAT32 分区尺寸无效或镜像不完整");
        lastCluster = (int) count + 1;
        if (!valid(root) || next(0) != (0x0fffff00 | media) || next(1) != MASK)
            throw new IOException("FAT32 根目录或保留表项异常，无法确认分配状态");
        pending.add(root);
    }

    private void readDirectory(int cluster, ByteBuffer data) throws IOException {
        boolean terminated = false;
        while (true) {
            checkCancelled();
            if (directoryClusters.size() >= 32768) throw limit("目录簇数量");
            if (!valid(cluster) || !directoryClusters.add(cluster))
                throw new IOException("FAT32 目录链越界、循环或交叉");
            int link = next(cluster);
            if (link < EOC && !valid(link)) throw new IOException("FAT32 目录链不完整");
            if (!terminated) {
                read(offset(cluster), data, clusterBytes);
                for (int at = 0; at < clusterBytes; at += 32) {
                    if (u8(data, at) == 0) {
                        terminated = true;
                        break;
                    }
                    if (++slots > MAX_SLOTS) throw limit("目录项数量");
                    if ((slots & 511) == 0) {
                        callback.progress(directories, slots);
                        checkCancelled();
                    }
                    record(data, at);
                }
            }
            // Even after the end marker, verify the chain is not cross-linked with another directory.
            if (link >= EOC) return;
            cluster = link;
        }
    }

    private void record(ByteBuffer data, int at) throws IOException {
        int first = u8(data, at), attr = u8(data, at + 11);
        if ((attr & 0x0f) == 0x0f || (attr & 8) != 0) return; // Long-name slots and volume labels.
        int start = (u16(data, at + 20) << 16) | u16(data, at + 26);
        long length = u32(data, at + 28);
        int span = (int) ((length + clusterBytes - 1) / clusterBytes);
        if (first != 0xe5) {
            if ((attr & 16) != 0) {
                if (first == '.' && (u8(data, at + 1) == ' ' || u8(data, at + 1) == '.')) return;
                if (!valid(start)) throw new IOException("FAT32 子目录位置无效");
                if (directories + pending.size() >= MAX_DIRECTORIES) throw limit("目录数量");
                pending.addLast(start);
            } else if (valid(start)) {
                protectLiveChain(start, Math.max(1, span));
            } else if (length != 0 || start != 0) {
                throw new IOException("在用文件的首簇无效，无法确认分配状态");
            }
            return;
        }
        if (!valid(start)) return;
        if ((attr & 0xd0) != 0 || length == 0 || span > lastCluster - start + 1) {
            claim(start, 1, null);
            return;
        }
        String ext = new String(data.array(), at + 8, 3, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
        if ("jpe".equals(ext)) ext = "jpg";
        RecoveryType type;
        switch (ext) {
            case "jpg": case "png": type = RecoveryType.IMAGE; break;
            case "mp4": type = RecoveryType.VIDEO; break;
            case "pdf": type = RecoveryType.DOCUMENT; break;
            default: claim(start, span, null); return;
        }
        StringBuilder name = new StringBuilder("deleted_").append(start);
        for (int n = 1; n < 8; n++) {
            int c = u8(data, at + n);
            if (c == ' ') continue;
            if (c < 32 || "\\/:*?\"<>|.".indexOf(c) >= 0) {
                claim(start, span, null);
                return;
            }
            if (n == 1) name.append('_');
            name.append(c < 128 && Character.isLetterOrDigit(c) ? (char) c : '_');
        }
        claim(start, span, new Entry(offset(start), length, name.append('.').append(ext).toString(), type));
    }

    // A damaged FAT can call a cluster free while a live directory entry or the previous
    // chain link still points at it. Exclude the unresolved remainder rather than recovering it.
    private void protectLiveChain(int cluster, int left) throws IOException {
        // File length bounds the fallback extent, not the reachable FAT chain. Brent's cycle
        // check uses constant space and one next() per cluster, including the global read budget.
        int anchor = cluster, window = 1, distance = 0;
        while (true) {
            int link = next(cluster);
            if (!valid(link)) {
                if (link == 0 || left > 1) claim(cluster, Math.min(left, lastCluster - cluster + 1), null);
                return;
            }
            if (link == anchor) throw new IOException("FAT32 在用文件的簇链存在循环");
            if (++distance == window) {
                anchor = link;
                window *= 2;
                distance = 0;
            }
            cluster = link;
            if (left > 1) left--;
        }
    }

    private static final class Claim {
        final int start, end;
        final Entry entry;

        Claim(int start, int count, Entry entry) {
            this.start = start;
            this.end = start + count;
            this.entry = entry;
        }
    }

    private void claim(int start, int count, Entry entry) throws IOException {
        if (claims.size() >= MAX_CLAIMS) throw limit("删除记录与冲突数量");
        claims.add(new Claim(start, count, entry));
    }

    private boolean free(int start, int end) throws IOException {
        for (int c = start; c < end; c++) {
            for (int copy = 0; copy < copies; copy++) if (fat(copy, c) != 0) return false;
        }
        return true;
    }

    private int next(int c) throws IOException {
        int link = fat(0, c);
        if (copies == 2 && link != fat(1, c)) throw new IOException("FAT32 分配表副本不一致");
        return link;
    }

    private int fat(int copy, int cluster) throws IOException {
        if (++fatLookups > 32_000_000) throw limit("分配表检查数量");
        if ((fatLookups & 1023) == 0) checkCancelled();
        long index = cluster * 4L;
        ByteBuffer page = fatPages[copy];
        long block = index / page.capacity() * page.capacity();
        if (cached[copy] != block) {
            read(fatStart + copy * fatBytes + block, page, (int) Math.min(page.capacity(), fatBytes - block));
            cached[copy] = block;
        }
        return page.getInt((int) (index - block)) & MASK;
    }

    private boolean valid(int c) { return c >= 2 && c <= lastCluster; }
    private long offset(int c) { return dataStart + (long) (c - 2) * clusterBytes; }

    // Check headers and structural ends inside the declared length. No full payload allocation.
    private boolean matches(Entry file) throws IOException {
        long start = file.offset, end = start + file.length;
        if (file.length < 16) return false;
        if (file.type == RecoveryType.VIDEO) return mp4(start, end, 0);
        if (file.type == RecoveryType.DOCUMENT) return pdf(start, end);
        return file.name.endsWith(".png") ? png(start, end) : jpeg(start, end);
    }

    private boolean jpeg(long start, long end) throws IOException {
        read(end - 2, scratch, 2);
        if (u16(scratch, 0) != 0xffd9) return false;
        read(start, scratch, 2);
        if (u16(scratch, 0) != 0xffd8) return false;
        boolean frame = false;
        for (long pos = start + 2; pos <= end - 6; ) {
            read(pos, scratch, 4);
            int marker = u8(scratch, 1), size = u16(scratch, 2);
            if (u8(scratch, 0) != 0xff || marker < 0xc0 || marker == 0xff
                    || (marker >= 0xd0 && marker <= 0xd9) || size < 2 || size > end - pos - 4) return false;
            if (marker >= 0xc0 && marker <= 0xc2) {
                if (size < 11) return false;
                read(pos + 4, scratch, 6);
                if (u16(scratch, 1) == 0 || u16(scratch, 3) == 0 || size != 8 + 3 * u8(scratch, 5)) return false;
                frame = true;
            }
            if (marker == 0xda) {
                if (!frame || size < 8 || pos + size + 2 >= end - 2) return false;
                read(pos + 4, scratch, 1);
                return size == 6 + 2 * u8(scratch, 0);
            }
            pos += size + 2;
        }
        return false;
    }

    private boolean png(long start, long end) throws IOException {
        if (end - start < 58) return false;
        read(start, scratch, 33);
        if (scratch.getLong(0) != 0x89504e470d0a1a0aL || scratch.getInt(8) != 13
                || !tag(12, "IHDR") || scratch.getInt(16) <= 0 || scratch.getInt(20) <= 0) return false;
        CRC32 crc = new CRC32();
        crc.update(scratch.array(), 12, 17);
        if (crc.getValue() != u32(scratch, 29)) return false;
        boolean pixels = false;
        for (long pos = start + 33; pos <= end - 12; ) {
            read(pos, scratch, 12);
            long size = u32(scratch, 0);
            if (size > end - pos - 12 || tag(4, "IHDR")) return false;
            if (tag(4, "IEND"))
                return pixels && pos + 12 == end && size == 0 && scratch.getInt(8) == 0xae426082;
            if (tag(4, "IDAT") && size > 0) pixels = true;
            pos += size + 12;
        }
        return false;
    }

    // Inspect exactly moov → trak → mdia → hdlr, never following arbitrary nesting.
    private boolean mp4(long start, long end, int depth) throws IOException {
        boolean media = false, video = false;
        long pos = start;
        while (pos < end) {
            if (end - pos < 8) return false;
            read(pos, scratch, 8);
            long size = u32(scratch, 0);
            int header = 8;
            if (size == 1) {
                if (end - pos < 16) return false;
                read(pos, scratch, 16);
                size = scratch.getLong(8);
                header = 16;
            }
            if (size < header || size > end - pos) return false;
            if (depth == 0 && pos == start) {
                if (!tag(4, "ftyp") || size < header + 8 || (size - header) % 4 != 0) return false;
                read(pos + header, scratch, 4);
                if (!(tag(0, "isom") || tag(0, "mp41") || tag(0, "mp42") || tag(0, "avc1")
                        || tag(0, "M4V ") || tag(0, "dash")
                        || (tag(0, "iso") && u8(scratch, 3) >= '2' && u8(scratch, 3) <= '9'))) return false;
            } else if (depth == 0 && tag(4, "mdat") && size > header) {
                media = true;
            } else if ((depth == 0 && tag(4, "moov")) || (depth == 1 && tag(4, "trak"))
                    || (depth == 2 && tag(4, "mdia"))) {
                video |= mp4(pos + header, pos + size, depth + 1);
            } else if (depth == 3 && tag(4, "hdlr") && size >= header + 24) {
                read(pos + header, scratch, 12);
                video |= tag(8, "vide");
            }
            pos += size;
        }
        return video && (depth != 0 || media);
    }

    private boolean pdf(long start, long end) throws IOException {
        read(start, scratch, 8);
        if (!tag(0, "%PDF-") || u8(scratch, 6) != '.'
                || !(tag(5, "2.0") || (u8(scratch, 5) == '1' && u8(scratch, 7) >= '0' && u8(scratch, 7) <= '7')))
            return false;
        int size = (int) Math.min(end - start, scratch.capacity());
        read(end - size, scratch, size);
        int eof = trimPdfSpace(size) - 5;
        if (eof < 0 || !tag(eof, "%%EOF")) return false;
        int last = trimPdfSpace(eof), first = last;
        while (first > 0 && digit(first - 1)) first--;
        int marker = trimPdfSpace(first) - 9;
        if (first == last || last - first > 10 || marker < 0 || !tag(marker, "startxref")) return false;
        long offset = 0;
        for (int i = first; i < last; i++) offset = offset * 10 + u8(scratch, i) - '0';
        long available = end - size + marker - start - offset;
        if (offset < 8 || available < 4) return false;
        // Traditional xref table or a PDF 1.5+ indirect cross-reference stream.
        read(start + offset, scratch, (int) Math.min(available, scratch.capacity()));
        if (tag(0, "xref")) return true;
        if (!digit(0)) return false;
        for (int i = 1; i <= scratch.limit() - 5; i++) if (tag(i, "/XRef")) return true;
        return false;
    }

    private boolean digit(int index) {
        return scratch.get(index) >= '0' && scratch.get(index) <= '9';
    }

    private int trimPdfSpace(int end) {
        while (end > 0) {
            int c = u8(scratch, end - 1);
            if (c != 9 && c != 10 && c != 12 && c != 13 && c != 32) break;
            end--;
        }
        return end;
    }

    private boolean tag(int at, String value) {
        for (int i = 0; i < value.length(); i++) if (scratch.get(at + i) != value.charAt(i)) return false;
        return true;
    }

    private static ByteBuffer little(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }
    private static int u8(ByteBuffer data, int at) { return data.get(at) & 255; }
    private static int u16(ByteBuffer data, int at) { return data.getShort(at) & 65535; }
    private static long u32(ByteBuffer data, int at) { return data.getInt(at) & 0xffffffffL; }

    private void read(long position, ByteBuffer buffer, int count) throws IOException {
        if (position < 0 || count < 0 || position > imageBytes - count) throw new IOException("镜像范围不完整");
        bytesRead += count;
        if (bytesRead > 128L * 1024 * 1024) throw limit("元数据读取量");
        buffer.clear();
        buffer.limit(count);
        while (buffer.hasRemaining()) {
            checkCancelled();
            if (++reads > 250_000) throw limit("镜像读取次数");
            int n = image.read(buffer, position + buffer.position());
            if (n <= 0) throw new IOException("无法完整读取镜像，请确认文件可随机访问");
        }
        buffer.flip();
    }

    private void checkCancelled() throws InterruptedIOException {
        if (callback.cancelled() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("已取消 FAT32 镜像扫描");
    }

    private static IOException limit(String resource) {
        return new IOException("FAT32 镜像超出扫描上限：" + resource);
    }
}
