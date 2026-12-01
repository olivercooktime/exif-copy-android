package com.exifcopy.mobile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

final class ExifCodec {
    private static final byte[] PREFIX = {'E', 'x', 'i', 'f', 0, 0};

    enum Format {
        JPG("jpg", "image/jpeg"), PNG("png", "image/png"), WEBP("webp", "image/webp"),
        HEIF("heic", "image/heic");
        final String extension;
        final String mime;
        Format(String extension, String mime) {
            this.extension = extension;
            this.mime = mime;
        }
    }

    record Range(String type, int start, int end) {}
    record Image(Format format, int width, int height, byte[] exif, List<Range> ranges,
                 int insertion, byte[] webpExtended, boolean webpAlpha, boolean animated) {}
    record Metadata(String takenAt, String recordedAt, String camera, String settings, boolean gps, boolean hasData) {
        String summary() {
            List<String> fields = new ArrayList<>();
            if (!takenAt.isEmpty()) fields.add("拍摄时间 " + takenAt);
            else if (!recordedAt.isEmpty()) fields.add("EXIF 记录时间 " + recordedAt);
            if (!camera.isEmpty()) fields.add("设备 " + camera);
            if (!settings.isEmpty()) fields.add(settings);
            if (gps) fields.add("含 GPS");
            return fields.isEmpty() ? "含其他 EXIF 字段" : String.join(" · ", fields);
        }
    }

    static byte[] source(byte[] bytes) throws IOException {
        Image image = inspect(bytes);
        if (image.exif == null || image.exif.length == 0) {
            throw new IOException("来源图没有 EXIF，请用「从文件选图」选择相机原文件。");
        }
        if (!metadata(image.exif).hasData) {
            throw new IOException("来源图的 EXIF 只有尺寸、方向等图像属性，没有拍摄信息。");
        }
        return image.exif;
    }

    static Image target(byte[] bytes) throws IOException {
        Image image = inspect(bytes);
        if (image.format == Format.HEIF) throw new IOException("HEIC 仅支持作为来源图。");
        if (image.width <= 0 || image.height <= 0) throw new IOException("无法识别目标图的像素尺寸。");
        return image;
    }

    static byte[] prepare(byte[] source, Image target) throws IOException {
        return prepare(source, target, orientation(target));
    }

    static int orientation(Image target) throws IOException {
        if (target.exif != null) {
            Tiff existing = new Tiff(target.exif);
            int candidate = existing.number(existing.root, 0x0112);
            if (candidate >= 1 && candidate <= 8) return candidate;
        }
        return 1;
    }

    static byte[] prepare(byte[] source, Image target, int orientation) throws IOException {
        byte[] adapted = new Tiff(source).adapt(target.width, target.height, orientation);
        if (target.format == Format.JPG && adapted.length > 65527) {
            throw new IOException("EXIF 超出 JPG 容量，请使用 PNG 或 WebP 目标图。");
        }
        return adapted;
    }

    static long write(OutputStream stream, byte[] bytes, Image target, byte[] exif) throws IOException {
        return switch (target.format) {
            case JPG -> {
                byte[] segment = new byte[10 + exif.length];
                segment[0] = (byte) 0xff;
                segment[1] = (byte) 0xe1;
                put16(segment, 2, 8 + exif.length, false);
                System.arraycopy(PREFIX, 0, segment, 4, PREFIX.length);
                System.arraycopy(exif, 0, segment, 10, exif.length);
                writeReplaced(stream, bytes, target, segment);
                yield target.insertion + 10L;
            }
            case PNG -> {
                byte[] chunk = new byte[12 + exif.length];
                put32(chunk, 0, exif.length, false);
                putAscii(chunk, 4, "eXIf");
                System.arraycopy(exif, 0, chunk, 8, exif.length);
                CRC32 crc = new CRC32();
                crc.update(chunk, 4, 4 + exif.length);
                put32(chunk, chunk.length - 4, crc.getValue(), false);
                writeReplaced(stream, bytes, target, chunk);
                yield target.insertion + 8L;
            }
            case WEBP -> writeWebp(stream, bytes, target, exif);
            default -> throw new IOException("不支持目标图的格式。");
        };
    }

    static Metadata verify(InputStream input, long offset, byte[] expected) throws IOException {
        long remaining = offset;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped > 0) remaining -= skipped;
            else if (input.read() >= 0) remaining--;
            else throw new IOException("导出文件不完整，无法回读 EXIF。");
        }
        byte[] buffer = new byte[8192];
        for (int at = 0; at < expected.length;) {
            int length = input.read(buffer, 0, Math.min(buffer.length, expected.length - at));
            if (length <= 0) throw new IOException("导出文件不完整，无法回读 EXIF。");
            for (int i = 0; i < length; i++) {
                if (buffer[i] != expected[at + i]) throw new IOException("导出后的 EXIF 与写入内容不符。");
            }
            at += length;
        }
        return metadata(expected);
    }

    static Metadata metadata(byte[] exif) throws IOException {
        Tiff tiff = new Tiff(exif);
        String date = tiff.string(tiff.sub, 0x9003);
        String zone = tiff.string(tiff.sub, 0x9011);
        if (!date.isEmpty() && !zone.isEmpty()) date += " " + zone;
        String recordedAt = tiff.string(tiff.root, 0x0132);
        if (recordedAt.isEmpty()) recordedAt = tiff.string(tiff.sub, 0x9004);
        String model = tiff.string(tiff.root, 0x0110);
        String make = tiff.string(tiff.root, 0x010f);
        String camera = model.isEmpty() ? make : model;
        List<String> settings = new ArrayList<>();
        int iso = tiff.number(tiff.sub, 0x8827);
        if (iso > 0) settings.add("ISO " + iso);
        double aperture = tiff.rational(tiff.sub, 0x829d);
        if (aperture > 0) settings.add(String.format(Locale.ROOT, "f/%.1f", aperture));
        double speed = tiff.rational(tiff.sub, 0x829a);
        if (speed > 0) settings.add(speed < 1
            ? "1/" + Math.round(1 / speed) + " s"
            : String.format(Locale.ROOT, "%.1f s", speed));
        boolean gps = tiff.hasGps();
        boolean hasData = !date.isEmpty() || !recordedAt.isEmpty() || !camera.isEmpty() || !settings.isEmpty() || gps ||
            tiff.hasFields(tiff.root, 0x010e, 0x013b, 0x8298, 0x9c9b, 0x9c9c, 0x9c9d, 0x9c9e, 0x9c9f) ||
            tiff.hasFields(tiff.sub, 0x8822, 0x8830, 0x8831, 0x8832, 0x9201, 0x9202, 0x9204,
                0x9206, 0x9207, 0x9209, 0x920a, 0x927c, 0x9286, 0xa405, 0xa420, 0xa430, 0xa431, 0xa433,
                0xa434, 0xa435);
        return new Metadata(date, recordedAt, camera, String.join(" · ", settings), gps, hasData);
    }

    private static Image inspect(byte[] bytes) throws IOException {
        if (starts(bytes, 0, new byte[]{(byte) 0xff, (byte) 0xd8})) return readJpeg(bytes);
        if (starts(bytes, 0, new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10})) return readPng(bytes);
        if (matches(bytes, 0, "RIFF") && matches(bytes, 8, "WEBP")) return readWebp(bytes);
        if (matches(bytes, 4, "ftyp") && bytes.length >= 16) {
            String[] brands = {"heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis"};
            int end = (int) Math.min(u32(bytes, 0, false), bytes.length);
            for (int at = 8; at + 4 <= end; at += at == 8 ? 8 : 4) {
                if (Arrays.asList(brands).contains(ascii(bytes, at, 4))) {
                    return new Image(Format.HEIF, 0, 0, readHeif(bytes), List.of(), 0, null, false, false);
                }
            }
        }
        throw new IOException("仅支持 JPG、PNG、WebP 和 HEIC 来源图。");
    }

    private static Image readJpeg(byte[] bytes) throws IOException {
        ArrayList<Range> ranges = new ArrayList<>();
        int width = 0, height = 0, insertion = 2, at = 2;
        byte[] exif = null;
        while (at < bytes.length) {
            int start = at;
            if (u8(bytes, at++) != 255) throw damaged("JPG");
            while (at < bytes.length && u8(bytes, at) == 255) at++;
            if (at == bytes.length) throw damaged("JPG");
            int marker = u8(bytes, at++);
            if (marker == 0xda || marker == 0xd9) break;
            if (marker == 1 || (marker >= 0xd0 && marker <= 0xd7)) continue;
            if (!valid(at, 2, bytes.length)) throw damaged("JPG");
            int size = u16(bytes, at, false);
            if (size < 2 || !valid(at, size, bytes.length)) throw damaged("JPG");
            int payload = at + 2;
            int end = at + size;
            if (marker == 0xe0 && insertion == start) insertion = end;
            if (marker == 0xe1 && size >= 8 && starts(bytes, payload, PREFIX)) {
                if (exif == null) exif = Arrays.copyOfRange(bytes, payload + 6, end);
                ranges.add(new Range("EXIF", start, end));
            }
            if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 &&
                marker != 0xcc && size >= 8) {
                height = u16(bytes, payload + 1, false);
                width = u16(bytes, payload + 3, false);
            }
            at = end;
        }
        return new Image(Format.JPG, width, height, exif, ranges, insertion, null, false, false);
    }

    private static Image readPng(byte[] bytes) throws IOException {
        ArrayList<Range> ranges = new ArrayList<>();
        int width = 0, height = 0, at = 8;
        byte[] exif = null;
        boolean animated = false;
        while (valid(at, 12, bytes.length)) {
            long length = u32(bytes, at, false);
            int payload = at + 8;
            if (!valid(payload, length + 4, bytes.length)) throw damaged("PNG");
            int end = payload + (int) length + 4;
            if (at == 8) {
                if (!matches(bytes, at + 4, "IHDR") || length != 13) throw damaged("PNG");
                width = (int) u32(bytes, payload, false);
                height = (int) u32(bytes, payload + 4, false);
            }
            if (matches(bytes, at + 4, "eXIf")) {
                if (exif == null) exif = tiffPayload(bytes, payload, end - 4);
                ranges.add(new Range("EXIF", at, end));
            }
            if (matches(bytes, at + 4, "acTL")) animated = true;
            if (matches(bytes, at + 4, "IEND")) {
                return new Image(Format.PNG, width, height, exif, ranges, 33, null, false, animated);
            }
            at = end;
        }
        throw damaged("PNG");
    }

    private static Image readWebp(byte[] bytes) throws IOException {
        if (8 + u32(bytes, 4, true) != bytes.length) throw damaged("WebP");
        ArrayList<Range> ranges = new ArrayList<>();
        int width = 0, height = 0, at = 12;
        byte[] exif = null;
        byte[] extended = null;
        boolean alpha = false;
        boolean animated = false;
        while (valid(at, 8, bytes.length)) {
            String type = ascii(bytes, at, 4);
            long size = u32(bytes, at + 4, true);
            int payload = at + 8;
            if (!valid(payload, size + size % 2, bytes.length)) throw damaged("WebP");
            int end = payload + (int) (size + size % 2);
            ranges.add(new Range(type, at, end));
            switch (type) {
                case "VP8X" -> {
                    if (size != 10) throw damaged("WebP");
                    extended = Arrays.copyOfRange(bytes, payload, payload + 10);
                    animated |= (u8(extended, 0) & 2) != 0;
                    width = 1 + u24(bytes, payload + 4);
                    height = 1 + u24(bytes, payload + 7);
                }
                case "VP8L" -> {
                    if (extended == null && size >= 5 && u8(bytes, payload) == 0x2f) {
                        long bits = u32(bytes, payload + 1, true);
                        width = 1 + (int) (bits & 0x3fff);
                        height = 1 + (int) ((bits >>> 14) & 0x3fff);
                        alpha = (bits & 0x10000000L) != 0;
                    }
                }
                case "VP8 " -> {
                    if (extended == null && size >= 10 && u24(bytes, payload + 3) == 0x2a019d) {
                        width = u16(bytes, payload + 6, true) & 0x3fff;
                        height = u16(bytes, payload + 8, true) & 0x3fff;
                    }
                }
                case "ALPH" -> alpha = true;
                case "ANIM", "ANMF" -> animated = true;
                case "EXIF" -> {
                    if (exif == null) exif = tiffPayload(bytes, payload, payload + (int) size);
                }
            }
            at = end;
        }
        if (at != bytes.length) throw damaged("WebP");
        return new Image(Format.WEBP, width, height, exif, ranges, 12, extended, alpha, animated);
    }

    private static byte[] readHeif(byte[] bytes) throws IOException {
        Range meta = named(boxes(bytes, 0, bytes.length), "meta");
        if (meta == null || meta.end - meta.start < 4) return null;
        List<Range> children = boxes(bytes, meta.start + 4, meta.end);
        Range info = named(children, "iinf");
        Range locations = named(children, "iloc");
        Range inline = named(children, "idat");
        if (info == null || locations == null || info.end - info.start < 6) return null;
        ArrayList<Long> ids = new ArrayList<>();
        int entriesAt = info.start + (u8(bytes, info.start) == 0 ? 6 : 8);
        for (Range entry : boxes(bytes, entriesAt, info.end)) {
            if (!entry.type.equals("infe") || entry.end - entry.start < 12) continue;
            int version = u8(bytes, entry.start);
            if (version == 2 && matches(bytes, entry.start + 8, "Exif")) {
                ids.add((long) u16(bytes, entry.start + 4, false));
            }
            if (version == 3 && entry.end - entry.start >= 14 && matches(bytes, entry.start + 10, "Exif")) {
                ids.add(u32(bytes, entry.start + 4, false));
            }
        }
        if (ids.isEmpty()) return null;
        Cursor c = new Cursor(bytes, locations.start, locations.end);
        int version = (int) c.read(1);
        if (version > 2) throw new IOException("暂不支持这张 HEIC 的元数据版本。");
        c.read(3);
        int offsets = (int) c.read(1);
        int bases = (int) c.read(1);
        long count = c.read(version < 2 ? 2 : 4);
        for (long i = 0; i < count; i++) {
            long id = c.read(version < 2 ? 2 : 4);
            int method = version > 0 ? (int) c.read(2) & 15 : 0;
            long reference = c.read(2);
            long base = c.read(bases >>> 4);
            long extentCount = c.read(2);
            boolean selected = ids.contains(id) && reference == 0 && (method == 0 || (method == 1 && inline != null));
            ArrayList<Range> pieces = new ArrayList<>();
            int total = 0;
            for (int j = 0; j < extentCount; j++) {
                if (version > 0) c.read(bases & 15);
                long offset = c.read(offsets >>> 4);
                long length = c.read(offsets & 15);
                if (!selected) continue;
                int boundary = method == 1 ? inline.end : bytes.length;
                if (base > boundary || offset > boundary) throw damaged("HEIC");
                long start = (method == 1 ? inline.start : 0L) + base + offset;
                if (!valid(start, length, boundary) || length > bytes.length - total) throw damaged("HEIC");
                pieces.add(new Range("Exif", (int) start, (int) (start + length)));
                total += (int) length;
            }
            if (total < 8) continue;
            byte[] item = new byte[total];
            int position = 0;
            for (Range piece : pieces) {
                int size = piece.end - piece.start;
                System.arraycopy(bytes, piece.start, item, position, size);
                position += size;
            }
            long start = 4 + u32(item, 0, false);
            if (!valid(start, 8, item.length)) throw damaged("HEIC");
            return tiffPayload(item, (int) start, item.length);
        }
        return null;
    }

    private static List<Range> boxes(byte[] bytes, int at, int end) throws IOException {
        if (!valid(at, 0, end)) throw damaged("HEIC");
        ArrayList<Range> boxes = new ArrayList<>();
        while (valid(at, 8, end)) {
            long size = u32(bytes, at, false);
            int header = 8;
            if (size == 1) {
                header = 16;
                if (!valid(at, header, end)) throw damaged("HEIC");
                size = new Cursor(bytes, at + 8, end).read(8);
            }
            if (size == 0) size = end - at;
            if (size < header || !valid(at, size, end)) throw damaged("HEIC");
            int next = at + (int) size;
            boxes.add(new Range(ascii(bytes, at + 4, 4), at + header, next));
            at = next;
        }
        return boxes;
    }

    private static Range named(List<Range> boxes, String name) {
        return boxes.stream().filter(box -> box.type.equals(name)).findFirst().orElse(null);
    }

    private static final class Cursor {
        final byte[] bytes;
        final int end;
        int position;
        Cursor(byte[] bytes, int position, int end) {
            this.bytes = bytes;
            this.position = position;
            this.end = end;
        }
        long read(int width) throws IOException {
            if (width > 8 || !valid(position, width, end) || (width == 8 && u8(bytes, position) > 127)) {
                throw damaged("HEIC");
            }
            long number = 0;
            for (int i = 0; i < width; i++) number = number * 256 + u8(bytes, position++);
            return number;
        }
    }

    private record Directory(TreeMap<Integer, Integer> entries, long next) {}

    private static final class Tiff {
        final byte[] bytes;
        final boolean little;
        final Directory root;
        final Directory sub;

        Tiff(byte[] bytes) throws IOException {
            this.bytes = bytes;
            little = matches(bytes, 0, "II");
            if (bytes.length < 8 || (!little && !matches(bytes, 0, "MM")) || u16(bytes, 2, little) != 42) {
                throw damaged("EXIF");
            }
            root = directory(u32(bytes, 4, little));
            long subOffset = value(root, 0x8769);
            sub = subOffset > 0 ? directory(subOffset) : null;
        }

        Directory directory(long offset) throws IOException {
            if (offset < 8 || !valid(offset, 2, bytes.length)) throw damaged("EXIF");
            int at = (int) offset;
            int count = u16(bytes, at, little);
            int size = 2 + 12 * count + 4;
            if (!valid(at, size, bytes.length)) throw damaged("EXIF");
            TreeMap<Integer, Integer> entries = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                int entry = at + 2 + 12 * i;
                entries.put(u16(bytes, entry, little), entry);
            }
            return new Directory(entries, u32(bytes, at + size - 4, little));
        }

        int number(Directory dir, int tag) {
            long value = value(dir, tag);
            return value <= Integer.MAX_VALUE ? (int) value : -1;
        }

        long value(Directory dir, int tag) {
            if (dir == null) return -1;
            Integer entry = dir.entries.get(tag);
            if (entry == null || u32(bytes, entry + 4, little) != 1) return -1;
            int type = u16(bytes, entry + 2, little);
            if (type == 3) return u16(bytes, entry + 8, little);
            if (type == 4 || type == 13) return u32(bytes, entry + 8, little);
            return -1;
        }

        private String string(Directory dir, int tag) {
            Integer entry = dir == null ? null : dir.entries.get(tag);
            if (entry == null || u16(bytes, entry + 2, little) != 2) return "";
            long size = u32(bytes, entry + 4, little);
            long start = size <= 4 ? entry + 8 : u32(bytes, entry + 8, little);
            if (!valid(start, size, bytes.length)) return "";
            int end = (int) Math.min(start + size, start + 120);
            int at = (int) start;
            while (at < end && bytes[at] != 0) at++;
            return ascii(bytes, (int) start, at - (int) start).trim();
        }

        private double rational(Directory dir, int tag) {
            Integer entry = dir == null ? null : dir.entries.get(tag);
            if (entry == null || u16(bytes, entry + 2, little) != 5 || u32(bytes, entry + 4, little) != 1) return 0;
            long start = u32(bytes, entry + 8, little);
            if (!valid(start, 8, bytes.length)) return 0;
            long denominator = u32(bytes, (int) start + 4, little);
            return denominator == 0 ? 0 : (double) u32(bytes, (int) start, little) / denominator;
        }

        private boolean hasGps() {
            long offset = value(root, 0x8825);
            if (offset < 8) return false;
            try {
                Directory gps = directory(offset);
                return hasFields(gps, 2) && hasFields(gps, 4);
            } catch (IOException ignored) {
                return false;
            }
        }

        private boolean hasFields(Directory dir, int... tags) {
            if (dir == null) return false;
            for (int tag : tags) {
                Integer entry = dir.entries.get(tag);
                if (entry != null && u32(bytes, entry + 4, little) > 0) {
                    if (u16(bytes, entry + 2, little) != 2 || !string(dir, tag).isEmpty()) return true;
                }
            }
            return false;
        }

        byte[] adapt(int width, int height, int orientation) throws IOException {
            int padded = bytes.length + bytes.length % 2;
            TreeMap<Integer, byte[]> subEntries = entries(sub);
            subEntries.put(0xa002, entry(0xa002, 4, width));
            subEntries.put(0xa003, entry(0xa003, 4, height));
            byte[] newSub = table(subEntries);
            TreeMap<Integer, byte[]> rootEntries = entries(root);
            for (int tag : new int[]{0x0111, 0x0117, 0x0144, 0x0145, 0x014a, 0x0201, 0x0202}) {
                rootEntries.remove(tag);
            }
            rootEntries.put(0x0100, entry(0x0100, 4, width));
            rootEntries.put(0x0101, entry(0x0101, 4, height));
            rootEntries.put(0x0112, entry(0x0112, 3, orientation));
            rootEntries.put(0x8769, entry(0x8769, 4, padded));
            byte[] newRoot = table(rootEntries);
            byte[] result = Arrays.copyOf(bytes, padded + newSub.length + newRoot.length);

            // Preserve TIFF-relative offsets. Detach the old thumbnail directory
            // and clear a standard JPEG thumbnail before appending the new IFDs.
            if (root.next != 0) {
                try {
                    Directory thumbnail = directory(root.next);
                    long at = value(thumbnail, 0x0201);
                    long size = value(thumbnail, 0x0202);
                    if (at >= 8 && size >= 2 && valid(at, size, bytes.length) && u8(bytes, (int) at) == 255 &&
                        u8(bytes, (int) at + 1) == 216) {
                        Arrays.fill(result, (int) at, (int) (at + size), (byte) 0);
                    }
                } catch (IOException ignored) {
                    // Invalid thumbnail directories are detached as well.
                }
            }
            put32(result, 4, padded + newSub.length, little);
            System.arraycopy(newSub, 0, result, padded, newSub.length);
            System.arraycopy(newRoot, 0, result, padded + newSub.length, newRoot.length);
            return result;
        }

        private TreeMap<Integer, byte[]> entries(Directory directory) {
            TreeMap<Integer, byte[]> result = new TreeMap<>();
            if (directory != null) {
                for (Map.Entry<Integer, Integer> field : directory.entries.entrySet()) {
                    int at = field.getValue();
                    result.put(field.getKey(), Arrays.copyOfRange(bytes, at, at + 12));
                }
            }
            return result;
        }

        private byte[] table(TreeMap<Integer, byte[]> entries) throws IOException {
            if (entries.size() > 65535) throw new IOException("来源 EXIF 字段过多。");
            byte[] result = new byte[6 + 12 * entries.size()];
            put16(result, 0, entries.size(), little);
            int position = 2;
            for (byte[] entry : entries.values()) {
                System.arraycopy(entry, 0, result, position, 12);
                position += 12;
            }
            return result;
        }

        private byte[] entry(int tag, int type, int value) {
            byte[] result = new byte[12];
            put16(result, 0, tag, little);
            put16(result, 2, type, little);
            put32(result, 4, 1, little);
            if (type == 3) put16(result, 8, value, little);
            else put32(result, 8, value, little);
            return result;
        }
    }

    private static void writeReplaced(OutputStream stream, byte[] bytes, Image target, byte[] segment) throws IOException {
        stream.write(bytes, 0, target.insertion);
        stream.write(segment);
        int at = target.insertion;
        for (Range range : target.ranges) {
            stream.write(bytes, at, range.start - at);
            at = range.end;
        }
        stream.write(bytes, at, bytes.length - at);
    }

    private static long writeWebp(OutputStream stream, byte[] bytes, Image target, byte[] exif) throws IOException {
        byte[] ext = target.webpExtended == null ? new byte[10] : target.webpExtended.clone();
        if (target.webpExtended == null) {
            put32(ext, 4, target.width - 1, true);
            int height = target.height - 1;
            ext[7] = (byte) height;
            ext[8] = (byte) (height >>> 8);
            ext[9] = (byte) (height >>> 16);
            if (target.webpAlpha) ext[0] |= 0x10;
        }
        ext[0] |= 8;
        byte[] extended = riffChunk("VP8X", ext);
        byte[] metadata = riffChunk("EXIF", exif);
        long size = 4L + extended.length + metadata.length;
        for (Range range : target.ranges) if (keepWebp(range)) size += range.end - range.start;
        byte[] header = Arrays.copyOf(bytes, 12);
        put32(header, 4, size, true);
        stream.write(header);
        stream.write(extended);
        long position = header.length + extended.length;
        long exifOffset = -1;
        for (Range range : target.ranges) {
            if (!keepWebp(range)) continue;
            if (exifOffset < 0 && range.type.equals("XMP ")) {
                exifOffset = position + 8;
                stream.write(metadata);
                position += metadata.length;
            }
            int length = range.end - range.start;
            stream.write(bytes, range.start, length);
            position += length;
        }
        if (exifOffset < 0) {
            exifOffset = position + 8;
            stream.write(metadata);
        }
        return exifOffset;
    }

    private static boolean keepWebp(Range range) {
        return !range.type.equals("VP8X") && !range.type.equals("EXIF");
    }

    private static byte[] riffChunk(String type, byte[] data) {
        byte[] chunk = new byte[8 + data.length + data.length % 2];
        putAscii(chunk, 0, type);
        put32(chunk, 4, data.length, true);
        System.arraycopy(data, 0, chunk, 8, data.length);
        return chunk;
    }

    private static IOException damaged(String format) {
        return new IOException(format + " 文件不完整或元数据损坏。");
    }

    private static byte[] tiffPayload(byte[] bytes, int start, int end) {
        if (end - start >= 6 && starts(bytes, start, PREFIX)) start += 6;
        return Arrays.copyOfRange(bytes, start, end);
    }

    private static boolean valid(long at, long size, int end) {
        return at >= 0 && size >= 0 && at <= end && size <= end - at;
    }

    private static boolean starts(byte[] bytes, int at, byte[] value) {
        if (!valid(at, value.length, bytes.length)) return false;
        for (int i = 0; i < value.length; i++) if (bytes[at + i] != value[i]) return false;
        return true;
    }

    private static boolean matches(byte[] bytes, int at, String text) {
        if (!valid(at, text.length(), bytes.length)) return false;
        for (int i = 0; i < text.length(); i++) if (u8(bytes, at + i) != text.charAt(i)) return false;
        return true;
    }

    private static String ascii(byte[] bytes, int at, int size) {
        return new String(bytes, at, size, StandardCharsets.US_ASCII);
    }

    private static int u8(byte[] b, int at) { return b[at] & 255; }

    private static int u16(byte[] b, int at, boolean little) {
        return little ? u8(b, at) | u8(b, at + 1) << 8 : u8(b, at) << 8 | u8(b, at + 1);
    }

    private static int u24(byte[] b, int at) { return u16(b, at, true) | u8(b, at + 2) << 16; }

    private static long u32(byte[] b, int at, boolean little) {
        return little ? u16(b, at, true) | (long) u16(b, at + 2, true) << 16
                      : (long) u16(b, at, false) << 16 | u16(b, at + 2, false);
    }

    private static void putAscii(byte[] b, int at, String value) {
        for (int i = 0; i < value.length(); i++) b[at + i] = (byte) value.charAt(i);
    }

    private static void put16(byte[] b, int at, int value, boolean little) {
        b[at + (little ? 0 : 1)] = (byte) value;
        b[at + (little ? 1 : 0)] = (byte) (value >>> 8);
    }

    private static void put32(byte[] b, int at, long value, boolean little) {
        put16(b, at + (little ? 0 : 2), (int) value, little);
        put16(b, at + (little ? 2 : 0), (int) (value >>> 16), little);
    }
}
