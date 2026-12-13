package io.github.kojaeeon.picolink;

import com.fazecast.jSerialComm.SerialPort;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import org.json.JSONObject;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

public final class Main {
    private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    private static final PrintStream ERR = new PrintStream(System.err, true, StandardCharsets.UTF_8);
    private static final Set<String> AI = Set.of("ai-check","ai-models","ai-ask","ai-ask-context");
    private static final String HELP = """
        PicoLink Java (Windows · Java 21)
        picolink list
        picolink ping|files --port COM4
        picolink receive --port COM4 --id F0123456789AB
        picolink send --port COM4 --file "example.txt"
        picolink ai-check|ai-models|ai-ask|ai-ask-context --port COM4
        """;
    record Command(String mode,String port,String extra) {}

    public static void main(String[] args) { System.exit(run(args)); }

    static Command parse(String[] args) {
        if (args.length == 0 || args.length == 1 && Set.of("-h","--help","help").contains(args[0]))
            return new Command("help",null,null);
        String mode = args[0];
        if (args.length == 1 && mode.equals("list")) return new Command(mode,null,null);
        if (args.length < 3 || !args[1].equals("--port")) throw new IllegalArgumentException("COM 포트를 지정하세요.");
        String port = args[2].toUpperCase(Locale.ROOT);
        if (!port.matches("COM[1-9][0-9]{0,9}") || Long.parseLong(port.substring(3)) > 0xffff_ffffL)
            throw new IllegalArgumentException("COM4 같은 포트 이름을 지정하세요.");
        if (args.length == 3 && (mode.equals("ping") || mode.equals("files") || AI.contains(mode))) return new Command(mode,port,null);
        if (args.length == 5 && mode.equals("receive") && args[3].equals("--id")) {
            String id=args[4].toUpperCase(Locale.ROOT);
            if (Outbox.validId(id)) return new Command(mode,port,id);
        }
        if (args.length == 5 && mode.equals("send") && args[3].equals("--file") && !args[4].isBlank())
            return new Command(mode,port,args[4]);
        throw new IllegalArgumentException("명령 인수를 확인하세요.");
    }

    private static int run(String[] args) {
        Command command;
        try { command = parse(args); }
        catch (IllegalArgumentException e) { ERR.println(e.getMessage()); ERR.print(HELP); return 2; }
        if (command.mode.equals("help")) { OUT.print(HELP); return 0; }
        boolean ai = AI.contains(command.mode);
        if (!System.getProperty("os.name").startsWith("Windows"))
            return fail(ai,"이 CLI는 Windows COM용입니다.",3);
        try {
            if (command.mode.equals("list")) { list(); return 0; }
            if (Set.of("receive","send").contains(command.mode) && System.console()==null)
                throw new IOException("대화형 터미널에서 YES로 확인해야 합니다.");
            boolean ask=command.mode.startsWith("ai-ask");
            var cancelled = new AtomicBoolean(false);
            byte[] bytes = new byte[0];
            if (ask) {
                if (System.console()!=null) throw new IOException("AI 질문은 대시보드에서 표준 입력으로 보내세요.");
                InputStream input = new BufferedInputStream(System.in);
                bytes = Ai.payload(input);
                Thread listener = new Thread(() -> {
                    try {
                        byte[] signal = input.readNBytes(7);
                        if (signal.length < 7 || Arrays.equals(signal,"CANCEL\n".getBytes(StandardCharsets.US_ASCII)))
                            cancelled.set(true);
                    } catch (IOException e) { cancelled.set(true); }
                }, "picolink-cancel");
                listener.setDaemon(true); listener.start();
            }
            try (Device d = new Device(command.port)) {
                Wire wire=d.wire;
                switch (command.mode) {
                    case "ping" -> { OUT.println("OPEN_OK "+command.port+" (115200 baud, 8N1)"); wire.ping(); OUT.println("PONG"); }
                    case "files" -> {
                        List<Outbox.Item> items=Outbox.files(wire);
                        if (items.isEmpty()) OUT.println("등록된 파일이 없습니다.");
                        for (Outbox.Item item : items) OUT.printf("%s  %d B  %s  %s%n",item.id(),item.size(),
                            item.registered().atZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),item.name());
                    }
                    case "receive" -> receive(wire,command.extra);
                    case "send" -> send(wire,command.port,command.extra);
                    default -> {
                        wire.ping(); emit(Ai.event("link"));
                        Ai.run(wire,command.mode,bytes,cancelled::get,Main::emit);
                    }
                }
            }
            return 0;
        } catch (PortUnavailable e) { return fail(ai,"OPEN_FAILED "+command.port+": "+e.getMessage(),ai?4:3); }
        catch (LinkageError e) { return fail(ai,"jSerialComm DLL을 로드하지 못했습니다. Windows 실행 정책과 Java 구성을 확인하세요.",3); }
        catch (IOException | IllegalArgumentException | SecurityException e) {
            return fail(ai,e.getMessage()==null?"PicoLink 작업 실패":e.getMessage(),4);
        }
    }
    private static void list() {
        var ports = Arrays.stream(SerialPort.getCommPorts()).filter(p -> p.getSystemPortName().matches("COM[1-9][0-9]{0,9}"))
            .sorted(Comparator.comparingLong(p -> Long.parseLong(p.getSystemPortName().substring(3)))).toList();
        if (ports.isEmpty()) OUT.println("NO_PORTS: Windows did not list any serial ports.");
        for (SerialPort port:ports) {
            OUT.print(port.getSystemPortName());
            if (port.getVendorID() >= 0 && port.getProductID() >= 0)
                OUT.printf("  USB %04X:%04X",port.getVendorID(),port.getProductID());
            OUT.println();
        }
    }
    private static void emit(JSONObject event) { OUT.println(event.toString()); }
    private static int fail(boolean ai,String message,int code) {
        if (ai) emit(Ai.event("error").put("message",message));
        else ERR.println(message);
        return code;
    }
    private static String clock() { return LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")); }
    private static LongConsumer progress(long total,long start) {
        long[] last={0};
        return offset -> {
            long now=System.nanoTime();
            if (offset == total || now-last[0]>=1_000_000_000L) {
                last[0]=now;
                OUT.printf(Locale.ROOT,"  %d / %d B (%.0f%%) · %.1f KiB/s%n",offset,total,
                    total==0?100:100.0*offset/total,offset/1024.0/Math.max(.001,(now-start)/1e9));
            }
        };
    }
    private static boolean confirm() {
        boolean ok="YES".equals(System.console().readLine("계속하려면 YES: "));
        if (!ok) OUT.println("취소했습니다.");
        return ok;
    }
    private static Path home() throws IOException {
        try {
            Path location=Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath();
            return Files.isDirectory(location) ? Path.of("").toRealPath() : location.toRealPath().getParent();
        } catch (java.net.URISyntaxException e) { throw new IOException("실행 폴더를 확인할 수 없습니다.",e); }
    }
    private static void receive(Wire wire,String id) throws IOException {
        Outbox.Item item=Outbox.files(wire).stream().filter(i -> i.id().equals(id)).findFirst()
            .orElseThrow(() -> new IOException("등록된 파일 ID가 아닙니다."));
        Path dir=home().resolve("received"), target=dir.resolve(item.name());
        if (Files.exists(target,NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        OUT.printf("%s (%d B) → %s%n", item.name(), item.size(), target);
        if (!confirm()) return;
        Files.createDirectories(dir);
        if (!dir.toRealPath().equals(dir) || Files.isSymbolicLink(dir))
            throw new IOException("received 폴더가 다른 위치를 가리킵니다.");
        long start=System.nanoTime();
        OUT.printf("[%s] 수신 시작%n",clock());
        Path saved=Outbox.receive(wire,item,dir,progress(item.size(),start));
        OUT.printf(Locale.ROOT,"[%s] 저장 완료: %s (%.1f초)%n",clock(),saved,(System.nanoTime()-start)/1e9);
    }
    private static void send(Wire wire,String port,String file) throws IOException {
        Path path=Path.of(file).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || !Outbox.validName(path.getFileName().toString()))
            throw new IOException("보낼 일반 파일의 경로와 이름을 확인하세요.");
        try (FileChannel ch=FileChannel.open(path,READ,NOFOLLOW_LINKS)) {
            long size=ch.size();
            if (size>Outbox.LIMIT) throw new IOException("파일당 최대 200 MB입니다.");
            OUT.printf("%s (%d B) → Pi inbox/%s · %s%n",path,size,path.getFileName(),port);
            if (!confirm()) return;
            InputStream data=Channels.newInputStream(ch);
            long crc=Outbox.checksum(data,size);
            ch.position(0);
            long start=System.nanoTime();
            OUT.printf("[%s] 송신 시작%n",clock());
            Outbox.send(wire,data,path.getFileName().toString(),size,crc,progress(size,start));
            OUT.printf(Locale.ROOT,"[%s] Pi 저장 완료 (%.1f초)%n",clock(),(System.nanoTime()-start)/1e9);
        }
    }

    private static final class PortUnavailable extends IOException {
        private static final long serialVersionUID = 1L;
        PortUnavailable(String reason) { super(reason); }
    }
    private static final class Device implements AutoCloseable {
        final SerialPort port;
        final Wire wire;
        Device(String name) throws IOException {
            port=SerialPort.getCommPort(name);
            port.setComPortParameters(115200,8,SerialPort.ONE_STOP_BIT,SerialPort.NO_PARITY);
            port.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED);
            port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING | SerialPort.TIMEOUT_WRITE_BLOCKING,100,2000);
            port.setDTR();
            if (!port.openPort()) throw new PortUnavailable("포트 번호 또는 다른 프로그램의 사용 여부를 확인하세요.");
            try {
                if (!port.setDTR() || !port.flushIOBuffers()) throw new PortUnavailable("COM 제어 신호 또는 버퍼 초기화에 실패했습니다.");
                wire=new Wire(port.getInputStream(),port.getOutputStream());
            } catch (IOException | RuntimeException | LinkageError e) { close(); throw e; }
        }
        public void close() { try { port.clearDTR(); } finally { port.closePort(); } }
    }
}
