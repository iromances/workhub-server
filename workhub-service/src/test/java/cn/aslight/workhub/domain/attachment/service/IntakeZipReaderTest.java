package cn.aslight.workhub.service.attachment;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntakeZipReaderTest {
    @Test
    void keepsDirectoriesAndExactDuplicateNamesInIndexOrder() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            int content = 0;
            for (String name : List.of("原型/", "原型/详情.html", "原型/详情.html")) {
                zip.putArchiveEntry(new ZipArchiveEntry(name));
                if (!name.endsWith("/")) {
                    zip.write(++content);
                }
                zip.closeArchiveEntry();
            }
        }
        byte[] zip = bytes.toByteArray();
        var entries = IntakeZipReader.list(zip);
        assertEquals(List.of(
                new IntakeZipReader.Entry(0, "原型/", true, 0),
                new IntakeZipReader.Entry(1, "原型/详情.html", false, 1),
                new IntakeZipReader.Entry(2, "原型/详情.html", false, 1)), entries);
        assertEquals(entries.get(2), IntakeZipReader.read(zip, 2).entry());
        assertArrayEquals(new byte[]{1}, IntakeZipReader.read(zip, 1).content());
        assertArrayEquals(new byte[]{2}, IntakeZipReader.read(zip, 2).content());
        for (int invalid : new int[]{-1, 0, 3}) {
            assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(zip, invalid));
        }
    }

    @Test
    void decodesLegacyChineseNamesAndReturnsNestedArchiveAsBytes() throws IOException {
        byte[] inner = zip("内部.txt", new byte[]{1, 2});
        byte[] outer = zip("附件/材料.zip", inner, Charset.forName("GBK"));
        assertEquals(List.of(new IntakeZipReader.Entry(0, "附件/材料.zip", false, inner.length)), IntakeZipReader.list(outer));
        assertArrayEquals(inner, IntakeZipReader.read(outer, 0).content());
    }

    @Test
    void rejectsUnsafePathsAndSymlinksWithoutReportingNames() throws IOException {
        for (String name : List.of("../private.txt", "a/../private.txt", "..\\private.txt", "/private.txt",
                "C:\\private.txt", "\\\\host\\private.txt", "a\nprivate.txt")) {
            byte[] zip = zip(name, new byte[0]);
            var error = assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(zip));
            assertFalse(error.getMessage().contains("private"));
            assertNull(error.getCause());
            assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(zip, 0));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            ZipArchiveEntry link = new ZipArchiveEntry("link");
            link.setUnixMode(0120777);
            zip.putArchiveEntry(link);
            zip.write("target".getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(bytes.toByteArray()));
    }

    @Test
    void rejectsBrokenDirectoryAndEncryptedOrInconsistentLocalHeaders() throws IOException {
        byte[] valid = zip("file.txt", new byte[]{1});
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(Arrays.copyOf(valid, valid.length - 1)));
        byte[] encrypted = valid.clone();
        encrypted[ZipEntry.LOCFLG] |= 1;
        encrypted[centralOffset(encrypted) + ZipEntry.CENFLG] |= 1;
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(encrypted));
        byte[] mismatched = valid.clone();
        mismatched[ZipEntry.LOCHDR] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(mismatched, 0));
    }

    @Test
    void checksCrcAndActualUncompressedLengthEvenWhenDirectoryUnderstatesSize() throws IOException {
        byte[] wrongCrc = zip("file.txt", new byte[]{1, 2, 3});
        wrongCrc[centralOffset(wrongCrc) + ZipEntry.CENCRC] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(wrongCrc, 0));
        byte[] wrongSize = zip("file.txt", new byte[]{1, 2, 3});
        buffer(wrongSize).putInt(centralOffset(wrongSize) + ZipEntry.CENLEN, 1);
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(wrongSize, 0));
    }

    @Test
    void limitsTheSelectedMemberWithoutExpandingOthers() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("large"));
            byte[] block = new byte[1024 * 1024];
            for (int i = 0; i < 32; i++) {
                zip.write(block);
            }
            zip.write(0);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("empty"));
            zip.closeEntry();
        }
        byte[] zip = bytes.toByteArray();
        assertEquals(2, IntakeZipReader.list(zip).size());
        assertArrayEquals(new byte[0], IntakeZipReader.read(zip, 1).content());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(zip, 0))
                .getMessage().contains("32 MiB"));
    }

    @Test
    void enforcesTheEntryLimitBeforeReadingEvenTheFirstFile() throws IOException {
        assertEquals(1000, IntakeZipReader.list(manyEntries(1000)).size());
        byte[] oversized = manyEntries(1001);
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(oversized));
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.read(oversized, 0));
        int end = oversized.length - ZipEntry.ENDHDR;
        buffer(oversized).putShort(end + ZipEntry.ENDTOT, (short) 1).putShort(end + ZipEntry.ENDSUB, (short) 1);
        assertThrows(IllegalArgumentException.class, () -> IntakeZipReader.list(oversized));
    }

    private static byte[] manyEntries(int count) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < count; i++) {
                zip.putNextEntry(new ZipEntry("entry-" + i));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] zip(String name, byte[] content) throws IOException {
        return zip(name, content, StandardCharsets.UTF_8);
    }

    private static byte[] zip(String name, byte[] content, Charset encoding) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, encoding)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static int centralOffset(byte[] zip) {
        return buffer(zip).getInt(zip.length - ZipEntry.ENDHDR + ZipEntry.ENDOFF);
    }

    private static ByteBuffer buffer(byte[] zip) {
        return ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
    }
}
