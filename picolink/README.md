# PicoLink Java 0.1.0

Windows용 PicoLink 0.5.3 CLI를 Java 21로 옮긴 버전입니다. Pi 서버나 Pico 펌웨어를 교체하지 않고 기존 **PING / PL3 / PL4**를 사용합니다. 기존 경로와 최신 Pi/Pico 설정이 이미 동작하는 환경을 기준으로 합니다.

## 빌드와 실행

JDK 21과 Maven으로 이 디렉터리에서 `mvn clean package`를 실행합니다. 빌드 후 `target/picolink.jar`와 `target/lib/`를 같은 폴더에 둡니다. 실행 PC에는 Java 21이 필요합니다. jSerialComm의 Windows DLL은 라이브러리 JAR 안에 있으며, Windows 기본 DLL이 아닙니다. 실행 PC의 승인된 정책에서 이 DLL의 로드를 허용해야 합니다.

```powershell
java -jar .\target\picolink.jar list
java -jar .\target\picolink.jar ping --port COM4
java -jar .\target\picolink.jar files --port COM4
java -jar .\target\picolink.jar receive --port COM4 --id F0123456789AB
java -jar .\target\picolink.jar send --port COM4 --file "C:\전송용\테스트.csv"
java -jar .\target\picolink.jar ai-check --port COM4
java -jar .\target\picolink.jar ai-models --port COM4
```

- COM 번호와 파일 ID는 실제 값으로 바꾸세요. Rust판이나 대시보드가 해당 COM을 사용 중이면 먼저 닫으세요.
- 양방향 파일은 **건당 200,000,000바이트**까지입니다. 송수신은 대화형 콘솔에서 **YES**를 입력해야 시작합니다. 수신은 JAR 옆 `received/`, 발신은 Pi inbox(서버에서 별도 활성화)에 저장합니다. 크기/CRC32를 확인하며 기존 파일을 덮어쓰지 않습니다. Pi 저장 응답을 못 받으면 자동 재전송하지 않고 inbox 확인을 요청합니다. CRC32는 전송 오류 검사이지 파일의 출처·안전 확인이 아닙니다.
- AI는 `ai-check`, `ai-models`, `ai-ask`, `ai-ask-context`를 제공합니다. 질문은 Rust판과 동일한 표준 입력 프레이밍(UTF-8 JSON 한 줄, 선택적 이전 텍스트, 현재 이미지), 출력은 JSON 줄 이벤트입니다. 질문을 보낸 뒤 응답까지 stdin을 열어두고 취소할 때 `CANCEL\n`을 씁니다. 헤더 128,000바이트, 이전 텍스트 1,000,000바이트, 현재 이미지 5 MiB. 질문 길이·이미지 형식·모델 선택은 Pi가 최종 검증합니다. Pi에서 COM AI를 이미 허용하고 설정한 경우에만 동작합니다.
- 이 프로젝트는 JAR CLI입니다. EXE 경로만 받는 대시보드에는 바로 꽂을 수 없습니다. 대시보드 연결 설정, Pi 서비스와 펌웨어는 변경하지 않았습니다.
- 승인된 기기·네트워크에서만 사용하세요. 기존 Pi↔Pico 구간은 암호화되지 않습니다. 임의 명령 실행, 자동 송수신, 정책 우회 기능은 없습니다.

## 검증

`mvn test`로 PING, 파일 프레임·CRC·덮어쓰기 방지, AI 프레임·이벤트·취소를 모의 스트림에서 확인할 수 있습니다. Windows PC에서 먼저 `list`와 `ping`으로 시작하고, 승인된 테스트 파일을 양방향 전송해 Rust판과 비교하세요. 실물 COM 속도와 회사 PC의 DLL 로드 여부는 별도 확인이 필요합니다.

참고: [Rust PicoLink 0.5.3](https://github.com/kojaeeon/rust_toy/tree/69040933200e2a3c4230a586653dd03bff908627/pico-link), [Pi·Pico 설정](https://github.com/kojaeeon/kja_pi/blob/4011a82e8cda7f36baa478e27a3e807254344265/docs/pico-firmware.md), [jSerialComm](https://fazecast.github.io/jSerialComm/).
