package com.tracedb.storage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Append-only Write-Ahead Log (WAL) with CRC32 integrity checksums,
 * fsync() crash durability, byte-offset random reads, and atomic log compaction.
 *
 * Line format:
 *   <CRC32_HEX>|<OP>|<TX_ID>|<VERSION>|<ESCAPED_KEY>|<ESCAPED_VALUE>\n
 */
public class WriteAheadLog {
    private final String filePath;
    private final boolean syncOnWrite;
    private int corruptedRecordCount;

    public WriteAheadLog(String filePath) {
        this(filePath, true);
    }

    public WriteAheadLog(String filePath, boolean syncOnWrite) {
        this.filePath = filePath;
        this.syncOnWrite = syncOnWrite;
        this.corruptedRecordCount = 0;
    }

    public String getFilePath() {
        return filePath;
    }

    public synchronized int getCorruptedRecordCount() {
        return corruptedRecordCount;
    }

    public synchronized long getFileSizeBytes() {
        File file = new File(filePath);
        return file.exists() ? file.length() : 0L;
    }

    /**
     * Appends a single record to disk, computes its CRC32 checksum, forces OS buffers
     * to physical storage via fsync(), and returns its exact starting byte offset.
     */
    public synchronized StorageRecord append(String op, long txId, long version,
                                             String key, String value) throws IOException {
        String safeVal = value == null ? "" : value;
        String payload = op + "|" + txId + "|" + version + "|" + escapeField(key) + "|" + escapeField(safeVal);
        long crc = computeCrc32(payload);
        String line = String.format("%08x|%s\n", crc, payload);
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);

        long offset;
        try (FileOutputStream fos = new FileOutputStream(filePath, true)) {
            offset = fos.getChannel().position();
            fos.write(bytes);
            fos.flush();
            if (syncOnWrite) {
                fos.getFD().sync();
            }
        }
        return new StorageRecord(offset, op, txId, version, key, safeVal, crc);
    }

    /**
     * Reads and validates every record in the WAL from byte 0.
     * Any corrupted or torn tail record (e.g., power loss mid-write) is skipped safely.
     */
    public synchronized List<StorageRecord> readAll() throws IOException {
        List<StorageRecord> records = new ArrayList<>();
        corruptedRecordCount = 0;
        File file = new File(filePath);
        if (!file.exists()) {
            return records;
        }

        byte[] allBytes = Files.readAllBytes(file.toPath());
        int pos = 0;
        int len = allBytes.length;

        while (pos < len) {
            int lineStart = pos;
            int lineEnd = pos;
            while (lineEnd < len && allBytes[lineEnd] != '\n') {
                lineEnd++;
            }

            int trimmedEnd = lineEnd;
            if (trimmedEnd > lineStart && allBytes[trimmedEnd - 1] == '\r') {
                trimmedEnd--;
            }

            if (trimmedEnd > lineStart) {
                String line = new String(allBytes, lineStart, trimmedEnd - lineStart, StandardCharsets.UTF_8);
                StorageRecord rec = parseAndValidate(lineStart, line);
                if (rec != null) {
                    records.add(rec);
                } else {
                    corruptedRecordCount++;
                }
            }

            pos = (lineEnd < len) ? lineEnd + 1 : len;
        }
        return records;
    }

    /**
     * Performs O(1) disk seek directly to a byte offset returned by the B-Tree index.
     */
    public synchronized StorageRecord readAtOffset(long offset) throws IOException {
        File file = new File(filePath);
        if (!file.exists() || offset < 0 || offset >= file.length()) {
            return null;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int b;
            while ((b = raf.read()) != -1 && b != '\n') {
                if (b != '\r') {
                    buffer.write(b);
                }
            }
            String line = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            return parseAndValidate(offset, line);
        }
    }

    /**
     * Compacts the WAL by writing only the current live keys to a temporary file
     * and atomically swapping it into place, reclaiming space from overwrites and tombstones.
     */
    public synchronized long compact(Map<String, String> liveEntries, long version,
                                     Map<String, Long> newOffsetsOut) throws IOException {
        long oldSize = getFileSizeBytes();
        Path targetPath = Path.of(filePath);
        Path tempPath = Path.of(filePath + ".tmp");

        try (FileOutputStream fos = new FileOutputStream(tempPath.toFile(), false)) {
            long offset = 0L;
            for (Map.Entry<String, String> entry : liveEntries.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                String payload = "SET|0|" + version + "|" + escapeField(key) + "|" + escapeField(val);
                long crc = computeCrc32(payload);
                String line = String.format("%08x|%s\n", crc, payload);
                byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
                fos.write(bytes);
                if (newOffsetsOut != null) {
                    newOffsetsOut.put(key, offset);
                }
                offset += bytes.length;
            }
            fos.flush();
            if (syncOnWrite) {
                fos.getFD().sync();
            }
        }

        try {
            Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }

        long newSize = getFileSizeBytes();
        return Math.max(0L, oldSize - newSize);
    }

    public synchronized void reset() throws IOException {
        File file = new File(filePath);
        if (file.exists()) {
            Files.delete(file.toPath());
        }
        corruptedRecordCount = 0;
    }

    private StorageRecord parseAndValidate(long offset, String line) {
        int firstPipe = line.indexOf('|');
        if (firstPipe <= 0) {
            return null;
        }
        String crcHex = line.substring(0, firstPipe);
        String payload = line.substring(firstPipe + 1);

        long expectedCrc;
        try {
            expectedCrc = Long.parseLong(crcHex, 16);
        } catch (NumberFormatException e) {
            return null;
        }

        long actualCrc = computeCrc32(payload);
        if (expectedCrc != actualCrc) {
            return null;
        }

        String[] parts = splitPayload(payload, 5);
        if (parts == null) {
            return null;
        }

        try {
            String op = parts[0];
            long txId = Long.parseLong(parts[1]);
            long version = Long.parseLong(parts[2]);
            String key = unescapeField(parts[3]);
            String value = unescapeField(parts[4]);
            return new StorageRecord(offset, op, txId, version, key, value, actualCrc);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String[] splitPayload(String payload, int expectedParts) {
        String[] result = new String[expectedParts];
        int start = 0;
        for (int i = 0; i < expectedParts - 1; i++) {
            int idx = payload.indexOf('|', start);
            if (idx < 0) {
                return null;
            }
            result[i] = payload.substring(start, idx);
            start = idx + 1;
        }
        result[expectedParts - 1] = payload.substring(start);
        return result;
    }

    public static long computeCrc32(String data) {
        CRC32 crc = new CRC32();
        crc.update(data.getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    private static String escapeField(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '|':  sb.append("\\p");  break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                default:   sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescapeField(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case '\\': sb.append('\\'); break;
                    case 'p':  sb.append('|');  break;
                    case 'n':  sb.append('\n'); break;
                    case 'r':  sb.append('\r'); break;
                    default:   sb.append(next);
                }
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
