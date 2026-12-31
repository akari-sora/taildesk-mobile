# TailDesk

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · 한국어 · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailDesk는 내 컴퓨터의 화면을 Android, iPhone, iPad에 보여 주고 거기서 조작하게 해 주는 앱입니다.

컴퓨터에서는 [TailRemote](https://github.com/LewisOrton/tailremote)가 실행 중이어야 합니다. Mac, Windows, Linux용의 별도 오픈 소스 프로그램입니다. TailDesk는 TailRemote에만 연결되며 VNC, Windows 원격 데스크톱, TeamViewer에는 연결되지 않습니다. TailRemote를 이미 쓰고 있거나 쓰려는 사람이 [Tailscale](https://tailscale.com)이나 같은 로컬 네트워크로 자기 컴퓨터에 연결할 때 쓰는 앱입니다.

![휴대폰과 태블릿의 컴퓨터 목록, 세로와 가로의 원격 화면, 키 줄](docs/showcase/android-0.3.0.png)

*0.3.0 버전의 Android 화면(데모 모드): 휴대폰과 태블릿의 컴퓨터 목록, 원격 화면, 키 줄.*

## 할 수 있는 일

| | Android | iPhone, iPad |
| --- | --- | --- |
| 터치를 트랙패드처럼 사용: 이동, 클릭, 오른쪽 클릭, 끌기, 스크롤, 확대 | 예 | 예 |
| 펜(S Pen, Apple Pencil)으로 직접 가리키기, 필압 없음 | 예 | 예 |
| 모든 언어의 텍스트 입력, Esc, Ctrl, 화살표, F1~F12, Windows용 Ctrl+Alt+Del | 예 | 예 |
| 컴퓨터 목록과 온라인 상태, 다른 컴퓨터를 통해 잠든 컴퓨터 깨우기 | 예 | 예 |
| 실제 키보드, 마우스, 터치패드 | 예 | 아니요 |
| 단축키 목록, 비밀번호 입력, 클립보드를 키 입력으로 보내기 | 예 | 아니요 |
| 텍스트를 양방향으로 복사하고 붙여넣기 | 예 | 아니요 |
| 컴퓨터 소리 듣기(처음에는 꺼져 있음) | 예 | 아니요 |
| 파일을 양방향으로 전송: 사진과 파일을 컴퓨터로, 컴퓨터에서 복사한 파일을 휴대폰으로 | 예 | 아니요 |
| 직접 만드는 단축키 버튼, 전체 컴퓨터 키보드, 화면 옆 검은 여백의 버튼 | 예 | 아니요 |
| 직접 터치(탭한 곳으로 포인터 이동), 보기 전용, 다른 앱 위의 작은 창 | 예 | 아니요 |
| 디스플레이 선택 | 예 | 주 디스플레이만 |
| 프레임 속도, 데이터 속도, 화면 크기 선택 | 예 | 아니요: 60 fps, 최대 25 Mbps |

한 번에 한 대의 컴퓨터만 보여 줍니다.

**어디까지 시험했나:** 0.3.0은 실제 휴대폰 한 대(Galaxy Note9, Android 10)에서 실제 Mac 한 대에 연결해 써 보았습니다. 키보드, 마우스, 터치패드는 에뮬레이터에서 확인했습니다. 0.4.0과 새로 들어간 기능은 모두 에뮬레이터에서만 시험했습니다. 아직 시험하지 않은 것: Windows나 Linux 컴퓨터, 태블릿, 실제 키보드나 마우스, 실제 iPhone. 자세한 내용은 [docs/TESTED.md](docs/TESTED.md)(영어)에 있습니다.

## 설치

**Android 9 이상**, 64비트: 이 프로젝트의 Releases에서 `TailDesk-0.4.1.apk`를 내려받아 휴대폰에서 엽니다. Android가 설치 허용을 묻습니다. 스토어에는 없으며 자동으로 업데이트되지 않습니다. 0.3.2 이후의 릴리스에는 파일이 두 개 있습니다. `TailDesk-<버전>.apk`가 휴대폰과 태블릿용이고, `TailDesk-<버전>-x86_64.apk`는 에뮬레이터와 Intel 또는 AMD 프로세서 Chromebook 전용입니다. 파일이 진짜인지 확인하려면:

```sh
apksigner verify --print-certs TailDesk-0.4.1.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner`는 Android SDK에 들어 있습니다: SDK 폴더의 `build-tools/<버전>/apksigner`.

**iPhone과 iPad(iOS 15 이상):** 완성된 앱은 없습니다. Xcode가 설치된 Mac에서 [직접 빌드](ios/README.md)(영어)해야 합니다.

## 연결

1. 컴퓨터에 TailRemote를 준비합니다. Mac에서는 "화면 기록"과 "손쉬운 사용"을 허용합니다.
2. TailRemote에 표시된 주소를 TailDesk에 입력합니다.
   - `https://…`는 Tailscale을 거칩니다. Tailscale이 켜져 있어야 하며 토큰은 필요 없습니다.
   - `http://192.168.…:포트`는 직접 연결(Direct 모드)입니다. TailRemote에 표시된 토큰도 입력합니다.
3. "연결"을 누릅니다. 이제 그 컴퓨터가 "내 기기"에 나타납니다. 길게 누르면 삭제됩니다.

컴퓨터가 없어도 "데모 모드"로 둘러볼 수 있습니다.

## 권한과 개인정보

- **아무도 지켜보지 않습니다.** 계정, 광고, 통계, 충돌 보고가 없습니다. 저희는 아무것도 받지 않습니다.
- **Android 권한:** 인터넷, 네트워크 상태 읽기(Tailscale과 Wi-Fi 주소를 찾기 위해), 알림과 포그라운드 서비스와 프로세서 절전 방지(앱을 떠나도 파일 전송을 끝내기 위해), 저장소(Android 9에서만, 받은 파일을 저장하기 위해), Android 16.1 이상에서는 실제 키보드의 Win 또는 ⌘ 키 받기. **iOS**는 직접 연결할 때 로컬 네트워크 권한을 묻습니다.
- **기기에 저장하는 것:** 컴퓨터의 이름과 주소, 깨우기에 쓰는 네트워크 카드 주소, 설정. 토큰, Tailscale 자격 증명, 무작위 기기 번호는 Android Keystore의 키로 암호화하거나 iOS 키체인에 둡니다. Android 백업에는 들어가지 않습니다.
- **앱을 열면** 목록의 모든 컴퓨터에 온라인인지 묻습니다. 토큰은 보내지 않습니다. Tailscale이 꺼져 있고 목록에 Tailscale이 필요한 컴퓨터가 있으면 Android 앱이 Tailscale 앱에 연결을 요청합니다.
- **`http`는 암호화되지 않습니다.** 토큰도 파일도, 암호화된 화면을 준비하는 교환도 그대로 전송됩니다. 믿을 수 있는 네트워크나 Tailscale 주소에서만 쓰세요. Android 앱은 사설 주소와 Tailscale 주소가 아닌 곳으로의 `http`를 거부합니다.
- **"Tailscale에서 가져오기"는 선택 사항입니다.** 직접 만든 자격 증명으로 `api.tailscale.com`에 기기 목록을 묻습니다. 직접 누를 때만 묻습니다.
- **클립보드:** 휴대폰의 클립보드는 "붙여넣기"나 "클립보드를 키 입력으로 전송"을 누를 때만 읽습니다. 컴퓨터에서 복사한 텍스트는 "휴대폰에 복사"를 누를 때만 휴대폰에 들어갑니다.
- **파일:** 앱에서 고르거나 TailDesk로 공유할 때만 컴퓨터로 보냅니다. 컴퓨터에서 복사한 파일은 목록에 나타나며 "휴대전화에 저장"을 누를 때만 휴대폰에 들어갑니다. *Download/TailDesk*에 저장됩니다.
- **다른 컴퓨터:** `https`로 연결하면 Android 앱이 그 컴퓨터에 같은 Tailscale 네트워크의 다른 TailRemote 컴퓨터를 묻습니다. 앱은 몇 대인지만 보여 주고, 어떤 것을 추가할지는 직접 고릅니다.

## 문제 신고

여기에 이슈를 열고 양식을 채워 주세요. 토큰은 절대 올리지 말고, 스크린샷의 주소와 이름은 가려 주세요. 보안 문제는 [SECURITY.md](SECURITY.md)(영어), 돕고 싶다면 [CONTRIBUTING.md](CONTRIBUTING.md)(영어)를 보세요.

## 빌드

`scripts/test.sh`는 테스트를 실행하고 `scripts/build-android.sh`는 APK를 만듭니다. [docs/BUILDING.md](docs/BUILDING.md)(영어)는 빈 컴퓨터에서 시작합니다. 바뀐 점은 [CHANGELOG.md](CHANGELOG.md)(영어)에 있습니다.

## 라이선스

[AGPL-3.0-only](LICENSE). 프로토콜의 출처와 포함된 소프트웨어의 라이선스는 [NOTICE.md](NOTICE.md)(영어)에 있습니다.

앱과 이 페이지의 번역은 기계 번역입니다. 수정 제안을 환영합니다.
