package cn.aslight.workhub.service.attachment;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

/** 只按中央目录中的序号访问附件。清单不解压，成员内容不落盘、不递归。 */
public final class IntakeZipReader {
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_MEMBER_BYTES = 32 * 1024 * 1024;
    private static final String INVALID = "ZIP 压缩包损坏或格式不受支持";

    private IntakeZipReader() {
    }

    public record Entry(int entryIndex, String name, boolean directory, long size) {}

    public record Member(Entry entry, byte[] content) {}

    public static List<Entry> list(byte[] zip) {
        return inspect(zip, (archive, entries) -> entries.stream().map(IndexedEntry::entry).toList());
    }

    public static Member read(byte[] zip, int entryIndex) {
        return inspect(zip, (archive, entries) -> {
            if (entryIndex < 0 || entryIndex >= entries.size()) {
                throw new Rejected("ZIP 成员序号超出范围");
            }
            IndexedEntry selected = entries.get(entryIndex);
            Entry entry = selected.entry();
            if (entry.directory()) {
                throw new Rejected("ZIP 目录不能作为文件读取");
            }
            if (entry.size() > MAX_MEMBER_BYTES) {
                throw new Rejected("ZIP 成员解压大小超过 32 MiB 上限");
            }

            // 不信任声明的大小。最多读声明长度再探测一字节，避免伪造小尺寸导致无限解压。
            byte[] content = new byte[(int) entry.size()];
            try (InputStream input = archive.getInputStream(selected.source())) {
                if (input.readNBytes(content, 0, content.length) != content.length || input.read() != -1) {
                    throw new Rejected("ZIP 成员大小校验失败");
                }
            }
            CRC32 crc = new CRC32();
            crc.update(content);
            if (crc.getValue() != selected.source().getCrc()) {
                throw new Rejected("ZIP 成员完整性校验失败");
            }
            return new Member(entry, content);
        });
    }

    private static <T> T inspect(byte[] zip, Operation<T> operation) {
        try {
            ByteBuffer data = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
            int count = checkDirectory(data);
            try (ZipFile archive = ZipFile.builder().setByteArray(zip).get()) {
                List<IndexedEntry> entries = new ArrayList<>(count);
                var sources = archive.getEntries();
                while (sources.hasMoreElements()) {
                    ZipArchiveEntry source = sources.nextElement();
                    if (entries.size() >= count || source.getSize() < 0 || source.getCrc() < 0) {
                        throw new Rejected(INVALID);
                    }
                    if (source.getGeneralPurposeBit().usesEncryption() || !archive.canReadEntryData(source)) {
                        throw new Rejected("不支持加密或压缩方式不兼容的 ZIP 成员");
                    }
                    checkLocalHeader(data, source);
                    String name = safeName(source);
                    Entry entry = new Entry(entries.size(), name, source.isDirectory(), source.getSize());
                    entries.add(new IndexedEntry(entry, source));
                }
                if (entries.size() != count) {
                    throw new Rejected(INVALID);
                }
                return operation.apply(archive, entries);
            }
        } catch (Rejected e) {
            throw new IllegalArgumentException(e.getMessage());
        } catch (IOException | RuntimeException e) {
            // 库异常可能包含文件名或路径，不向 MCP 返回原始消息或异常链。
            throw new IllegalArgumentException(INVALID);
        }
    }

    /** ZipFile 打开时即加载全部元数据，先按实际目录记录数设限，避免伪造条目总数。 */
    private static int checkDirectory(ByteBuffer data) throws Rejected {
        int last = data.limit() - ZipEntry.ENDHDR;
        for (int end = last; end >= Math.max(0, last - 0xffff); end--) {
            if (data.getInt(end) != ZipEntry.ENDSIG || unsignedShort(data, end + ZipEntry.ENDCOM) != last - end) {
                continue;
            }
            int count = unsignedShort(data, end + ZipEntry.ENDTOT);
            int offset = data.getInt(end + ZipEntry.ENDOFF);
            if (count > MAX_ENTRIES) {
                throw new Rejected("ZIP 成员数量超过 1000 项上限");
            }
            if (offset < 0 || offset > end || unsignedShort(data, end + ZipEntry.ENDSUB) != count) {
                throw new Rejected(INVALID);
            }
            int position = offset;
            for (int i = 0; i < count; i++) {
                if (data.getInt(position) != ZipEntry.CENSIG) {
                    throw new Rejected(INVALID);
                }
                position += ZipEntry.CENHDR + unsignedShort(data, position + ZipEntry.CENNAM)
                        + unsignedShort(data, position + ZipEntry.CENEXT) + unsignedShort(data, position + ZipEntry.CENCOM);
            }
            if (position > end || position - offset != data.getInt(end + ZipEntry.ENDSIZ)
                    || data.getInt(position) == ZipEntry.CENSIG) {
                throw new Rejected(INVALID);
            }
            return count;
        }
        throw new Rejected(INVALID);
    }

    private static int unsignedShort(ByteBuffer data, int position) {
        return Short.toUnsignedInt(data.getShort(position));
    }

    private static void checkLocalHeader(ByteBuffer data, ZipArchiveEntry source) throws Rejected {
        int offset = Math.toIntExact(source.getLocalHeaderOffset());
        int start = offset + ZipEntry.LOCHDR;
        int end = start + unsignedShort(data, offset + ZipEntry.LOCNAM);
        byte[] rawName = source.getRawName();
        if (data.getInt(offset) != ZipEntry.LOCSIG || unsignedShort(data, offset + ZipEntry.LOCFLG) != source.getRawFlag()
                || unsignedShort(data, offset + ZipEntry.LOCHOW) != source.getMethod()
                || !Arrays.equals(rawName, 0, rawName.length, data.array(), start, end)) {
            throw new Rejected(INVALID);
        }
    }

    private static String safeName(ZipArchiveEntry source) throws IOException {
        String name = source.getName();
        // 兼容未标记 UTF-8 的旧中文压缩包，保留标准 Unicode 扩展字段的优先级。
        if (source.getNameSource() != ZipArchiveEntry.NameSource.UNICODE_EXTRA_FIELD) {
            ByteBuffer raw = ByteBuffer.wrap(source.getRawName());
            try {
                name = StandardCharsets.UTF_8.newDecoder().decode(raw).toString();
            } catch (CharacterCodingException e) {
                if (source.getGeneralPurposeBit().usesUTF8ForNames()) {
                    throw new Rejected(INVALID);
                }
                name = Charset.forName("GBK").newDecoder().decode(raw.rewind()).toString();
            }
        }
        name = name.replace('\\', '/');
        if (source.isUnixSymlink() || name.isBlank() || name.startsWith("/") || name.contains(":")
                || name.chars().anyMatch(Character::isISOControl) || Arrays.asList(name.split("/")).contains("..")) {
            throw new Rejected("ZIP 成员路径不安全");
        }
        return name;
    }

    private record IndexedEntry(Entry entry, ZipArchiveEntry source) {}

    @FunctionalInterface
    private interface Operation<T> {
        T apply(ZipFile archive, List<IndexedEntry> entries) throws IOException;
    }

    private static final class Rejected extends IOException {
        private Rejected(String message) {
            super(message);
        }
    }
}
