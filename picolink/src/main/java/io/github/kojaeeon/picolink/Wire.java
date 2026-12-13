package io.github.kojaeeon.picolink;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.function.LongSupplier;

final class Wire {
    @FunctionalInterface interface Hook { void run() throws IOException; }
    private final InputStream input;
    private final OutputStream output;
    private final LongSupplier clock;
    private long whole, idle;
    private final Hook none = () -> {};
    private final byte[] single = new byte[1];

    Wire(InputStream input, OutputStream output) {
        this(input, output, System::nanoTime);
    }

    Wire(InputStream input, OutputStream output, LongSupplier clock) {
        this.input = new BufferedInputStream(input, 4096);
        this.output = output;
        this.clock = clock;
        resetBounds();
    }

    void resetBounds() {
        long now = clock.getAsLong();
        whole = now + 14_400_000_000_000L;
        idle = now + 5_000_000_000L;
    }

    long deadline(int seconds) { return clock.getAsLong() + seconds * 1_000_000_000L; }
    void write(String value) throws IOException { byte[] bytes = value.getBytes(StandardCharsets.UTF_8); write(bytes, 0, bytes.length); }
    void write(byte[] bytes, int start, int size) throws IOException { output.write(bytes, start, size); output.flush(); }

    int chunk(byte[] dest, int start, int len, long deadline, boolean idleBound, Hook hook) throws IOException {
        while (true) {
            long now = clock.getAsLong();
            if (now - deadline >= 0 || now - whole >= 0 || (idleBound && now - idle >= 0))
                throw new IOException("Pico 응답 시간 초과");
            hook.run();
            try {
                int count = input.read(dest, start, len);
                if (count < 0) throw new EOFException("Pico 연결이 끊겼습니다.");
                if (count > 0) {
                    idle = clock.getAsLong() + 5_000_000_000L;
                    return count;
                }
            } catch (InterruptedIOException e) {
                if (Thread.currentThread().isInterrupted()) throw e;
            }
        }
    }

    int fileChunk(byte[] dest, int length) throws IOException { return chunk(dest, 0, length, whole, true, none); }

    byte[] frame(int count, int seconds, Hook hook) throws IOException {
        byte[] bytes = new byte[count];
        long end = deadline(seconds);
        for (int pos = 0; pos < count;) pos += chunk(bytes, pos, count-pos, end, false, hook);
        return bytes;
    }

    String line(int limit, long end, boolean idleBound, Hook hook) throws IOException {
        var out = new ByteArrayOutputStream();
        while (true) {
            chunk(single, 0, 1, end, idleBound, hook);
            if (single[0] == '\n') return decode(out.toByteArray());
            if (out.size() == limit) throw new IOException("Pico 응답 줄이 너무 깁니다.");
            out.write(single[0]);
        }
    }

    String outboxLine() throws IOException { return checked(line(255, whole, true, none)); }
    String aiLine(int seconds, Hook hook) throws IOException {
        String line = line(96, deadline(seconds), false, hook);
        if (!line.chars().allMatch(c -> c >= 32 && c <= 126)) throw new IOException("잘못된 AI 응답 헤더");
        return line;
    }
    static String checked(String line) throws IOException {
        if (!line.startsWith("ERR ")) return line;
        throw new IOException(switch (line.substring(4)) {
            case "SENDER_OFFLINE" -> "Pi 전송 서비스에 연결할 수 없습니다.";
            case "WIFI_OFFLINE" -> "Pico Wi-Fi 연결을 확인하세요.";
            case "ITEM_CHANGED" -> "파일이 변경됐습니다. 목록을 다시 확인하세요.";
            case "UPLOAD_DISABLED" -> "Pi inbox가 꺼져 있습니다. --inbox 설정을 확인하세요.";
            case "EXISTS" -> "Pi inbox에 같은 이름의 파일이 있습니다.";
            case "AI_DISABLED" -> "Pi의 COM AI 기능이 꺼져 있습니다.";
            case "AI_UPSTREAM" -> "OpenRouter 호출에 실패했습니다.";
            case "AI_CONFIG" -> "Pi의 OpenRouter 설정을 확인하세요.";
            case "AI_REQUEST" -> "질문·모델·이미지를 확인하세요.";
            case "AI_BUSY" -> "다른 AI 요청을 처리 중입니다.";
            default -> "Pico 또는 Pi가 요청을 거절했습니다.";
        });
    }
    static void expect(String actual, String expected) throws IOException {
        if (!checked(actual).equals(expected)) throw new IOException("예상한 Pico 응답이 아닙니다: " + expected);
    }
    void ping() throws IOException {
        write("PING\n");
        expect(line(32, deadline(2), false, none).replaceFirst("\\r$", ""), "PONG");
    }
    static String decode(byte[] value) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value)).toString();
    }
}
