package io.github.kojaeeon.picolink;

import java.io.*;
import java.util.function.*;
import org.json.*;

final class Ai {
    static final int META = 128_000, CONTEXT = 1_000_000, IMAGE = 5 * 1024 * 1024, REPLY = 768 * 1024;
    static JSONObject event(String type) { return new JSONObject().put("type", type); }

    static byte[] payload(InputStream stdin) throws IOException {
        var header = new ByteArrayOutputStream();
        for (int b; (b=stdin.read()) != -1;) {
            header.write(b);
            if (b == '\n') {
                byte[] head = header.toByteArray();
                JSONObject meta = parse(head);
                int size = bounded(meta.opt("size"), 0, IMAGE);
                int context = meta.has("context_size") ? bounded(meta.opt("context_size"), 1, CONTEXT) : 0;
                byte[] bytes = new byte[head.length + context + size];
                System.arraycopy(head, 0, bytes, 0, head.length);
                if (stdin.readNBytes(bytes,head.length,context+size) != context+size)
                    throw new EOFException("AI 요청 본문이 부족합니다.");
                return bytes;
            }
            if (header.size() == META) break;
        }
        throw new IOException("잘못된 AI 요청 헤더");
    }

    private static int bounded(Object value,int min,int max) throws IOException {
        if (!(value instanceof Number) || !value.toString().matches("[0-9]{1,7}"))
            throw new IOException("잘못된 AI 첨부 길이");
        int size = Integer.parseInt(value.toString());
        if (size < min || size > max) throw new IOException("AI 첨부 한도 초과");
        return size;
    }

    private static JSONObject parse(byte[] bytes) throws IOException {
        try {
            JSONTokener tokener = new JSONTokener(Wire.decode(bytes));
            JSONObject json = new JSONObject(tokener);
            if (tokener.nextClean() != 0) throw new JSONException("trailing data");
            return json;
        } catch (JSONException e) { throw new IOException("잘못된 AI JSON"); }
    }

    static void run(Wire wire, String mode, byte[] body, BooleanSupplier cancel, Consumer<JSONObject> emit) throws IOException {
        boolean ask = mode.equals("ai-ask") || mode.equals("ai-ask-context");
        Wire.Hook none = () -> {};
        wire.resetBounds();
        if (ask && cancel.getAsBoolean()) { emit.accept(event("cancelled")); return; }
        wire.write(switch (mode) {
            case "ai-check" -> "PL4 CHECK\n";
            case "ai-models" -> "PL4 MODELS\n";
            case "ai-ask","ai-ask-context" -> "PL4 ASK "+body.length+"\n";
            default -> throw new IOException("잘못된 AI 명령");
        });
        if (mode.equals("ai-check")) {
            Wire.expect(wire.aiLine(6, none),"AI READY");
            emit.accept(event("ready")); return;
        }
        if (ask) {
            Wire.expect(wire.aiLine(6, none),"READY");
            int meta = 0;
            while (meta < body.length && body[meta++] != '\n') {}
            for (int pos = 0; pos < body.length;) {
                if (cancel.getAsBoolean()) { emit.accept(event("cancelled")); return; }
                int count = Math.min(Outbox.BLOCK, body.length-pos);
                wire.write(body,pos,count);
                Wire.expect(wire.aiLine(6,none),"ACK");
                pos += count;
                emit.accept(event("progress").put("sent",Math.max(0,pos-meta)));
            }
            if (cancel.getAsBoolean()) {
                wire.write("X"); emit.accept(event("cancelled")); return;
            }
            wire.write("F");
            Wire.expect(wire.aiLine(6,none),"WORK");
            emit.accept(event("waiting"));
        }
        boolean[] stopped = {false};
        Wire.Hook watch = () -> {
            if (ask && !stopped[0] && cancel.getAsBoolean()) { wire.write("X"); stopped[0] = true; }
        };
        String header = wire.aiLine(82, watch);
        if (header.equals("CANCELLED") || ask && cancel.getAsBoolean() && !header.startsWith("JSON ")) {
            emit.accept(event("cancelled")); return;
        }
        Wire.checked(header);
        if (!header.matches("JSON [0-9]{1,6}")) throw new IOException("잘못된 AI 응답 길이");
        int size = bounded(Integer.valueOf(header.substring(5)), 1, REPLY);
        byte[] response = wire.frame(size,35,watch);
        if (ask && cancel.getAsBoolean()) { emit.accept(event("cancelled")); return; }
        JSONObject json = parse(response);
        if (ask && json.opt("text") instanceof String text) emit.accept(event("reply").put("text",text));
        else if (!ask && json.opt("models") instanceof JSONArray models) emit.accept(event("models").put("models",models));
        else throw new IOException("잘못된 AI 응답");
    }
}
