package io.github.kojaeeon.picolink;

import org.junit.Test;
import org.json.JSONObject;
import java.io.*;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public final class ProtocolTest {
    final ByteArrayOutputStream sent = new ByteArrayOutputStream();
    static final String ID = "F0123456789AB";
    static final String ITEM = "ITEM "+ID+" 3 352441c2 2026-12-07T00:00:00+00:00 테스트.csv\n";
    Wire device(String replies) { return new Wire(new ByteArrayInputStream(replies.getBytes(UTF_8)),sent); }
    String writes() { return sent.toString(UTF_8); }
    Outbox.Item item() { return new Outbox.Item(ID,3,0x352441c2L,OffsetDateTime.parse("2026-12-07T00:00:00Z"),"테스트.csv"); }

    @Test public void pingAndPortValidation() throws Exception {
        device("PONG\r\n").ping();
        assertEquals("PING\n",writes());
        assertEquals("COM12",Main.parse(new String[]{"ping","--port","com12"}).port());
        assertThrows(IllegalArgumentException.class,() -> Main.parse(new String[]{"ping","--port","COM03"}));
    }

    @Test public void badPingDoesNotRetry() {
        assertThrows(IOException.class,() -> device("PONG hi\n").ping());
        assertEquals("PING\n",writes());
    }

    @Test public void listBoundsNamesAndDuplicateIds() throws Exception {
        assertEquals(item(),Outbox.files(device(ITEM+"END\n")).getFirst());
        assertThrows(IOException.class,() -> Outbox.files(device(ITEM+ITEM+"END\n")));
        for (String name:List.of("../secret","AUX.txt","COM¹.log","doc.txt:ads","end.","..","foo\u202ebar"))
            assertFalse(name,Outbox.validName(name));
        assertTrue(Outbox.validName("테스트 결과.csv"));
        assertEquals(200_000_000L,Outbox.size("200000000"));
        assertThrows(IOException.class,() -> Outbox.size("200000001"));
    }

    @Test public void receiveAndRejectOverwriteAndCleanBadCrc() throws Exception {
        Path dir=Files.createTempDirectory("picolink-test");
        try {
            var saved=Outbox.receive(device("BEGIN 3 352441c2\nabcEND\n"),item(),dir,n -> {});
            assertEquals("abc",Files.readString(saved));
            assertEquals("PL3 GET "+ID+" 3 352441c2\n",writes());
            assertThrows(FileAlreadyExistsException.class,() -> Outbox.receive(device(""),item(),dir,n -> {}));
            Files.delete(saved);
            assertThrows(IOException.class,() -> Outbox.receive(device("BEGIN 3 352441c2\nabxEND\n"),item(),dir,n -> {}));
            try(var files=Files.list(dir)) { assertEquals(0,files.count()); }
        } finally { Files.deleteIfExists(dir.resolve(item().name())); Files.delete(dir); }
    }

    @Test public void uploadCommitsOnlyUnchangedFileAndNeedsStored() throws Exception {
        Outbox.send(device("READY\nACK\nSTORED\n"),new ByteArrayInputStream("abc".getBytes(UTF_8)),"abc.txt",3,0x352441c2,n -> {});
        assertEquals("PL3 PUT 3 352441c2 6162632e747874\nabcEND\n",writes());
        sent.reset();
        assertThrows(IOException.class,() -> Outbox.send(device("READY\nACK\n"),new ByteArrayInputStream("abx".getBytes(UTF_8)),"abc.txt",3,0x352441c2,n -> {}));
        assertFalse(writes().endsWith("END\n"));
        assertThrows(IOException.class,() -> Outbox.send(device("READY\nACK\n"),new ByteArrayInputStream("abc".getBytes(UTF_8)),"abc.txt",3,0x352441c2,n -> {}));
    }

    @Test public void uploadSplitsAt4096AndReportsProgress() throws Exception {
        byte[] data = new byte[5000];
        Arrays.fill(data,(byte)'a');
        long crc=Outbox.checksum(new ByteArrayInputStream(data),data.length);
        var progress=new ArrayList<Long>();
        Outbox.send(device("READY\nACK\nACK\nSTORED\n"),new ByteArrayInputStream(data),"한국어.bin",data.length,crc,progress::add);
        assertEquals(List.of(4096L,5000L),progress);
        assertTrue(writes().startsWith("PL3 PUT 5000 "+Outbox.crc(crc)+" "));
    }

    @Test public void aiReadsBoundedInputWithoutConsumingCancel() throws Exception {
        String body = new JSONObject().put("size",3).put("context_size",2).put("goal","가".repeat(20_000))+"\n[]img";
        InputStream in=new ByteArrayInputStream((body+"CANCEL\n").getBytes(UTF_8));
        assertArrayEquals(body.getBytes(UTF_8),Ai.payload(in));
        assertEquals("CANCEL\n",new String(in.readAllBytes(),UTF_8));
        for(String bad:List.of("{\"size\":\"0\"}\n","{\"size\":5242881}\n","{\"size\":0,\"context_size\":0}\n","{\"size\":1}\n"))
            assertThrows(IOException.class,() -> Ai.payload(new ByteArrayInputStream(bad.getBytes(UTF_8))));
    }

    @Test public void aiAskAndModelEvents() throws Exception {
        String reply="{\"text\":\"안녕\"}";
        byte[] body="{\"size\":0,\"goal\":\"안녕\"}\n".getBytes(UTF_8);
        List<JSONObject> events=new ArrayList<>();
        Ai.run(device("READY\nACK\nWORK\nJSON "+reply.getBytes(UTF_8).length+"\n"+reply),"ai-ask-context",body,() -> false,events::add);
        assertEquals(List.of("progress","waiting","reply"),events.stream().map(e -> e.getString("type")).toList());
        assertEquals("안녕",events.getLast().getString("text"));
        assertEquals("PL4 ASK "+body.length+"\n"+new String(body,UTF_8)+"F",writes());
        events.clear();
        reply="{\"models\":[]}";
        Ai.run(device("JSON "+reply.length()+"\n"+reply),"ai-models",new byte[0],() -> false,events::add);
        assertEquals("models",events.getFirst().getString("type"));
    }

    @Test public void aiCancelBeforeFinishAndWhileWaiting() throws Exception {
        byte[] body="{\"size\":0}\n".getBytes(UTF_8);
        List<JSONObject> events=new ArrayList<>();
        AtomicBoolean cancel=new AtomicBoolean();
        Ai.run(device("READY\nACK\n"),"ai-ask",body,cancel::get,e -> {events.add(e);cancel.set(true);});
        assertTrue(writes().endsWith("X"));
        assertFalse(writes().contains("\nF"));
        assertEquals("cancelled",events.getLast().getString("type"));
        sent.reset(); cancel.set(false);
        Ai.run(device("READY\nACK\nWORK\nCANCELLED\n"),"ai-ask",body,cancel::get,e -> {
            events.add(e); if (e.getString("type").equals("waiting")) cancel.set(true);
        });
        assertTrue(writes().endsWith("FX"));
        assertEquals("cancelled",events.getLast().getString("type"));
    }
 
    @Test public void timeoutsAreBounded() {
        var time=new java.util.concurrent.atomic.AtomicLong();
        InputStream timeout=new InputStream() {
            @Override public int read() throws IOException { throw new InterruptedIOException(); }
            @Override public int read(byte[] b,int off,int len) throws IOException { throw new InterruptedIOException(); }
        };
        var wire=new Wire(timeout,sent,() -> time.getAndAdd(500_000_000L));
        assertThrows(IOException.class,wire::ping);
        assertEquals("PING\n",writes());
    }
}
