package io.github.kojaeeon.picolink;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.LongConsumer;
import java.util.zip.CRC32;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

final class Outbox {
    static final long LIMIT = 200_000_000;
    static final int BLOCK = 4096;
    record Item(String id, long size, long crc, OffsetDateTime registered, String name) {}
    static boolean validId(String id) { return id.matches("F[0-9A-F]{12}"); }
    static boolean validName(String name) {
        if (name.isEmpty() || name.getBytes(UTF_8).length > 180 || name.startsWith(".") || name.startsWith(" ")
                || name.endsWith(".") || name.endsWith(" ")) return false;
        if (name.codePoints().anyMatch(c -> Character.isISOControl(c) || "<>:\"/\\|?*".indexOf(c) >= 0 ||
                c >= 0x202a && c <= 0x202e || c >= 0x2066 && c <= 0x2069)) return false;
        String stem = name.split("\\.",2)[0].stripTrailing().toUpperCase(Locale.ROOT);
        return !stem.matches("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]");
    }
    static long size(String value) throws IOException {
        if (!value.matches("[0-9]{1,10}")) throw new IOException("잘못된 파일 크기");
        long size = Long.parseLong(value);
        if (size > LIMIT) throw new IOException("파일당 최대 200 MB입니다.");
        return size;
    }
    static String crc(long value) { return String.format(Locale.ROOT, "%08x", value); }

    static List<Item> files(Wire wire) throws IOException {
        wire.resetBounds();
        wire.write("PL3 FILES\n");
        var items = new ArrayList<Item>();
        var seen = new HashSet<String>();
        for (String line; !(line = wire.outboxLine()).equals("END");) {
            String[] p = line.split(" ",6);
            if (items.size() == 64 || p.length != 6 || !p[0].equals("ITEM") || !validId(p[1]) ||
                    !seen.add(p[1]) || !p[3].matches("[a-fA-F0-9]{8}") || !validName(p[5]))
                throw new IOException("잘못된 파일 목록 응답");
            try { items.add(new Item(p[1],size(p[2]),Long.parseLong(p[3],16),OffsetDateTime.parse(p[4]),p[5])); }
            catch (java.time.DateTimeException e) { throw new IOException("잘못된 등록 시각"); }
        }
        return List.copyOf(items);
    }

    static Path receive(Wire wire, Item item, Path dir, LongConsumer progress) throws IOException {
        if (!validId(item.id) || !validName(item.name) || item.size < 0 || item.size > LIMIT ||
                item.crc < 0 || item.crc > 0xffff_ffffL) throw new IOException("잘못된 파일 정보");
        Path target = dir.resolve(item.name);
        if (Files.exists(target, NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Path temp = Files.createTempFile(dir, ".pico-", ".part");
        try {
            wire.resetBounds();
            String signature = item.size + " " + crc(item.crc);
            wire.write("PL3 GET " + item.id + " " + signature + "\n");
            Wire.expect(wire.outboxLine(), "BEGIN "+signature);
            byte[] buf = new byte[BLOCK];
            CRC32 checksum = new CRC32();
            long offset = 0;
            try (FileChannel channel = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS);
                    OutputStream out = Channels.newOutputStream(channel)) {
                while (offset < item.size) {
                    int n = wire.fileChunk(buf, (int)Math.min(buf.length,item.size-offset));
                    out.write(buf, 0, n);
                    checksum.update(buf, 0, n);
                    progress.accept(offset += n);
                }
                Wire.expect(wire.outboxLine(), "END");
                if (checksum.getValue() != item.crc) throw new IOException("CRC32 불일치");
                channel.force(true);
            }
            return Files.move(temp, target);  // no replace
        } finally { Files.deleteIfExists(temp); }
    }

    private static int readBlock(InputStream in, byte[] buffer, int size) throws IOException {
        if (in.readNBytes(buffer,0,size) != size) throw new IOException("송신 파일 길이가 변경됐습니다.");
        return size;
    }
    static long checksum(InputStream in, long size) throws IOException {
        CRC32 crc = new CRC32();
        byte[] block = new byte[64*1024];
        for (long n = size; n > 0;) {
            int count = readBlock(in,block,(int)Math.min(n,block.length));
            crc.update(block,0,count); n -= count;
        }
        if (in.read() != -1) throw new IOException("송신 파일 길이가 변경됐습니다.");
        return crc.getValue();
    }

    static void send(Wire wire, InputStream input, String name, long size, long prior, LongConsumer progress) throws IOException {
        if (!validName(name) || size < 0 || size > LIMIT) throw new IOException("잘못된 송신 파일 이름 또는 크기");
        wire.resetBounds();
        wire.write("PL3 PUT "+size+" "+crc(prior)+" "+HexFormat.of().formatHex(name.getBytes(UTF_8))+"\n");
        Wire.expect(wire.outboxLine(), "READY");
        byte[] block = new byte[BLOCK];
        CRC32 actual = new CRC32();
        for (long offset = 0; offset < size;) {
            int count = readBlock(input,block,(int)Math.min(size-offset,block.length));
            wire.write(block,0,count);
            Wire.expect(wire.outboxLine(),"ACK");
            actual.update(block,0,count);
            progress.accept(offset += count);
        }
        if (input.read() != -1 || actual.getValue() != prior)
            throw new IOException("송신 파일이 바뀌어 확정하지 않았습니다.");
        wire.write("END\n");
        try { Wire.expect(wire.outboxLine(),"STORED"); }
        catch (IOException e) { throw new IOException("Pi 저장 확인 실패. 재시도 전 Pi inbox를 확인하세요: " + e.getMessage(), e); }
    }
}
