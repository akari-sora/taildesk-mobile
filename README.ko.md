# taildesk-mobile

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · 한국어 · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailRemote 호스트용 모바일 클라이언트입니다(프로토콜은 v2.3.1까지 확인, 실제 호스트 세션 기록은 v2.1.0). 코어는 Rust로 작성했으며, Android(Kotlin)와 iOS(Swift)는 각각 그 위에 얇은 셸을 얹었습니다.
라이선스는 AGPL-3.0(버전 3 전용, `AGPL-3.0-only`)이며, 전문은 [LICENSE](LICENSE)에 있습니다. 프로토콜의 출처와 그 밖의 참고 사항은 [NOTICE.md](NOTICE.md)를 참조하십시오.

## 쇼케이스

![TailDesk: 가로 모드의 iPhone 시뮬레이터에 표시된 원격 Mac 데스크톱, Android 에뮬레이터에 표시된 원격 Windows 데스크톱, 그리고 Mac 호스트 자체의 화면](docs/showcase/hero.png)

**아래의 휴대폰 화면은 모두 에뮬레이터 또는 시뮬레이터에서 찍은 실제 스크린샷**이며, GitHub Actions 머신에서 에뮬레이터 또는 시뮬레이터 자체의 스크린샷 명령으로 저장했고 내용은 보정하지 않았습니다
(세로 방향으로 저장된 가로 모드 스크린샷은 똑바로 회전했습니다). 그림의 프레임, 배경, 캡션은 `tools/showcase/make_gallery.py`로 배치했습니다.

### 실제 호스트에 연결

![iOS 시뮬레이터의 TailDesk가 macOS의 TailRemote v2.1.0에 연결된 모습: 원격 데스크톱, 휴대폰에서 입력한 텍스트, 터치 이벤트를 세는 호스트 쪽 창, 그리고 오른쪽에는 호스트 자체의 화면](docs/showcase/real-session.png)

**iOS.** iOS 시뮬레이터의 TailDesk가 Direct 모드로 TailRemote v2.1.0 호스트에 연결했으며, 둘 다 같은 GitHub Actions macOS 머신에서 실행되었습니다(커밋 `53f491a`, `.github/workflows/real-host.yml`).
휴대폰에는 그 Mac의 데스크톱이 표시됩니다. 휴대폰에서 보낸 텍스트가 호스트에 열려 있는 문서에 나타나며, 오른쪽 그림은 호스트 자체에서 찍은 것입니다.
그런 다음 UI 테스트가 앱에 터치를 주입했고, 그동안 호스트의 작은 모니터 창이 도착한 것을 세었습니다. 한 손가락 드래그는 호스트의 포인터를 움직였고, 탭은 왼쪽 클릭이 되었으며, 두 손가락 탭은 오른쪽 클릭이 되었고,
길게 누른 뒤 드래그하면 왼쪽 버튼이 눌린 상태로 유지되었으며, 두 손가락 팬은 스크롤이 되었고, Esc 키와 키보드로 입력한 텍스트가 도착했습니다.
데스크톱의 문서, 모니터 창, 배경화면은 테스트 스크립트가 열고 설정한 것입니다.

![Android 에뮬레이터의 TailDesk가 Windows의 TailRemote v2.1.0에 연결된 모습: 원격 데스크톱, 휴대폰에서 메모장에 입력한 텍스트, 탭으로 연 시작 메뉴, 그리고 오른쪽에는 호스트 자체의 화면](docs/showcase/real-session-android.png)

**Android.** Android 에뮬레이터(API 34, GitHub Actions Linux 머신에서 실행)의 TailDesk가 Windows를 실행하는 두 번째 머신의 TailRemote v2.1.0 호스트에 Direct 모드로 연결했으며,
워크플로가 두 머신 사이에 설정하는 WireGuard 터널을 거쳤습니다(커밋 `f577960`).
약 5초 만에 연결되었습니다. 휴대폰에서 보낸 텍스트가 호스트의 메모장에 나타났고, 스와이프는 호스트의 포인터를 움직였으며, 탭은 시작 메뉴를 열었고, 길게 누른 뒤 드래그하자 창이 이동했으며,
연결은 화면 회전을 거쳐 실행이 끝날 때까지(약 5분) 유지되었습니다.

여기서 다루지 않는 것: 터치는 손가락으로 한 것이 아니라 테스트 도구가 주입했습니다. Android의 두 손가락 제스처와 iPhone 가로 모드에서의 드래그는 수행하지 않았습니다.
Tailscale Serve 모드와 실제 휴대폰은 시도해 보지 않았습니다(아래 "확인한 것과 확인하지 않은 것" 참조).

### Android

![Android 화면 여덟 개: 연결 페이지, 연결 실패 메시지, 연결 중, 다시 연결 중, 불안정, 원격 화면, 특수 키 줄, 설정](docs/showcase/android-screens.png)

Android 14(API 34, x86_64) 에뮬레이터, 커밋 `97fff0b`의 디버그 APK입니다.
모서리에 "데모 화면"이라고 표시된 것은 앱에 내장된 데모 모드입니다. 테스트 패턴은 앱이 로컬에서 직접 그리고, 네트워크로는 아무것도 오가지 않으며, 입력도 전송되지 않습니다.
연결 중, 다시 연결 중, 불안정 상태도 레이아웃을 보여 주기 위해 데모 모드가 직접 켠 것이며, 실제로 진행 중인 연결이 아닙니다.

### iOS

![iOS 화면 여덟 개: 연결 페이지, 연결 실패 메시지, 연결 중, 다시 연결 중, 불안정, 원격 화면, 특수 키 줄, 설정](docs/showcase/ios-screens.png)

iPhone 시뮬레이터(Xcode 16.4), 커밋 `97fff0b`의 서명되지 않은 빌드입니다. 이 세트도 데모 모드이며, 실제 호스트에 연결한 화면은 위 섹션에 있습니다.

### 가로 모드

![가로 모드 iPhone의 원격 Mac 데스크톱과 가로 모드 Android 휴대폰의 원격 Windows 데스크톱(둘 다 실제 호스트에 연결된 상태에서 캡처)](docs/showcase/landscape.png)

위와 같은 연결이며, 각 휴대폰은 연결한 뒤에 가로 모드로 돌렸습니다.

### 슬라이드쇼

![같은 스크린샷 세트로 만든 슬라이드쇼](docs/showcase/tour.gif)

데모 모드의 **정지 스크린샷**을 차례로 이어 붙여 만든 슬라이드쇼입니다. **화면 녹화가 아니며**, 전환 애니메이션과 제스처 애니메이션은 여기서 볼 수 없습니다.

### 부드러움(에뮬레이터와 시뮬레이터에서의 대략적인 측정)

| 항목 | Android 에뮬레이터 | iOS 시뮬레이터 |
|---|---|---|
| 첫 화면까지의 콜드 스타트, 3회 실행 | 4014, 2828, 2358 ms(`am start -W`의 TotalTime) | 300, 341, 301 ms(프로세스 시작부터 첫 프레임까지) |
| 데모 모드의 프레임 시간 | 91프레임, 중앙값 109 ms, 90번째 백분위수 150 ms(`dumpsys gfxinfo`, 중간에 명령으로 화면을 스와이프함) | 매번 250프레임, 평균 16.67 ms, 25 ms를 넘는 프레임 0개(디스플레이 새로 고침 콜백 사이의 간격) |

이 수치는 **대략적인 참고용일 뿐입니다**. Android 에뮬레이터에는 GPU가 없어 소프트웨어로 렌더링했으므로, 측정된 느림은 앱과 에뮬레이터 중 어느 한쪽의 탓으로 돌릴 수 없습니다. iOS 시뮬레이터는 클라우드 Mac에서 실행되었으며 휴대폰을 대표하지 않습니다.
측정한 것은 데모 모드(로컬에서 그린 패턴)이며, **실제 영상 디코딩 경로가 아닙니다**. 실제 휴대폰에서, 그리고 실제 호스트를 상대로 한 지연 시간과 프레임 드롭은 측정하지 않았습니다.
이 수치는 커밋 `0ca23d8`의 GitHub Actions 실행에서 나온 것입니다.

### 테스트 출력

Linux x86_64에서 실행한 `cargo test --workspace`의 출력 원문은 [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt)에 있습니다(테스트 95개 통과, 커밋 `53f491a` 기준).

## 구성

| 경로 | 내용 |
|---|---|
| `crates/tr-proto` | HTTP 시그널링용 타입, 입력 패킷 형식, H.264/HEVC 액세스 유닛 및 SPS 파싱, 화면 좌표 변환, 다시 연결 간격 |
| `crates/tr-input` | 포인터, 스크롤 휠, 키보드, 텍스트 입력을 위한 상태 머신 |
| `crates/tr-rtc` | `str0m` 0.26.0으로 작성한 WebRTC 세션, IO 스레드 하나에서 동작 |
| `crates/tr-ffi` | iOS용 C API(`include/taildesk_ffi.h`), 그리고 Android용 JNI 진입점과 MediaCodec 디코딩 |
| `tools/desktop-smoke` | 데스크톱에서 호스트를 상대로 연결을 한 번 실행하는 명령줄 도구 |
| `android/` | Android 앱의 소스와 Gradle 설정 파일(`*.gradle.kts`, Gradle 래퍼는 없음). [android/README.md](android/README.md) 참조 |
| `ios/` | iOS 앱의 소스와 XcodeGen 프로젝트 기술 파일 `project.yml`(`.xcodeproj`는 없으며, XcodeGen으로 생성합니다). [ios/README.md](ios/README.md) 참조 |

두 플랫폼의 앱은 GitHub Actions에서 빌드했으며(아래 "클라우드 빌드" 참조) 실제 기기에서는 실행해 보지 않았습니다. Android 에뮬레이터, iOS 시뮬레이터, `desktop-smoke`는 각각 실제 호스트에 연결했습니다(아래 "확인한 것과 확인하지 않은 것" 참조).

`tr-ffi`는 동적 라이브러리와 정적 라이브러리를 모두 생성합니다(`crate-type = ["cdylib", "staticlib"]`). Android는 `libtr_ffi.so`를 사용합니다.
iOS 출력 디렉터리에는 `libtr_ffi.dylib`와 `libtr_ffi.a`가 나란히 놓이므로, `ios/project.yml`은 `-ltr_ffi`를 쓰는 대신 `.a`를 전체 경로로 링크합니다.

## 데스크톱에서 빌드 및 테스트

Rust 1.89 이상과 C 컴파일러가 필요합니다(이유는 아래 "암호화 백엔드" 참조).

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

`desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]`의 종료 코드:
0 키프레임을 하나 이상 수신함; 1 연결 전 단계가 실패함; 2 엔진 오류; 3 키프레임 없음; 4 연결이 끊어짐.
`kill-held-input`은 의도적으로 갑자기 종료하며 항상 0을 반환합니다. 종료 코드 0은 각 모드가 시험하려는 동작이 올바르다는 뜻이 아니며, 그것은 호스트 쪽에서 확인해야 합니다.

## 암호화 백엔드

워크스페이스는 `str0m`의 `rust-crypto` 기능을 사용합니다. 이 구성에서도 여전히 C와 어셈블리를 컴파일합니다:

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto`는 `dimpl`의 `rcgen` 기능을 활성화하고, `dimpl`의 `rcgen` 기능은 자체의 `aws-lc-rs` 기능을 끌어옵니다.
따라서 Android용으로 빌드하려면 NDK 툴체인(`aarch64-linux-android-clang`)이 필요하며, 없으면 빌드가 `aws-lc-sys` 빌드 스크립트에서 멈춥니다.

`cargo tree`를 보면, 대신 `str0m`의 `apple-crypto` 기능을 쓰면 `aws-lc-sys`가 의존성 그래프에 없습니다.
의존성 그래프만 살펴보았으며, 아무것도 컴파일하지 않았습니다. `str0m-apple-crypto`의 빌드 스크립트는 Swift 툴체인을 사용합니다. 워크스페이스는 지금까지 이것으로 전환하지 않았습니다.

## 클라우드 빌드

`.github/workflows/ci.yml`이 GitHub Actions에서 빌드하므로, Mac이나 Android SDK를 직접 갖출 필요가 없습니다:

| 작업 | 머신 | 하는 일 | 실행 시점 |
|---|---|---|---|
| Rust 코어 | Linux | 빌드, 테스트, `host-typecheck`, 그리고 `rust-version`에 선언된 최소 버전으로 하는 검사 | 푸시할 때마다 |
| Android | Linux | NDK로 `libtr_ffi.so`를 빌드합니다(arm64-v8a, x86_64). Gradle이 단위 테스트를 실행하고 디버그 APK를 조립합니다 | 푸시할 때마다 |
| Android 에뮬레이터 스크린샷 | Linux | 에뮬레이터에 APK를 설치하고, 데모 인수를 사용해 각 화면을 캡처하며, 시작 시간과 프레임 시간을 대략적으로 측정합니다 | 수동으로 트리거하거나, 커밋 메시지에 `[ci shot]`이 포함된 경우 |
| iOS | macOS | XcodeGen이 프로젝트를 생성하고, 단위 테스트를 실행하고, Rust 정적 라이브러리를 빌드하고, 시뮬레이터용으로 앱을 빌드하며(서명 없음), 데모 인수를 사용해 각 화면을 캡처하고, 시작 시간과 프레임 시간을 대략적으로 측정합니다 | 수동으로 트리거하거나, 커밋 메시지에 `[ci ios]`가 포함된 경우 |
| 실제 호스트에 연결(`real-host.yml`) | Windows, Linux, macOS | TailRemote v2.1.0 호스트를 내려받아 Windows 또는 macOS 머신에서 실행합니다. `desktop-smoke`와 iOS 시뮬레이터는 그 같은 머신에서 연결합니다. Android 에뮬레이터는 두 번째 머신인 Linux 머신에서 실행되며(호스팅 머신 가운데 Linux 머신에 에뮬레이터가 필요로 하는 하드웨어 가속이 있습니다) 두 머신 사이에 설정한 WireGuard 터널을 통해 Windows 호스트에 도달합니다. Direct 모드로 연결하고, 터치와 키보드 입력을 구동하며, 스크린샷을 찍습니다 | main이 아닌 브랜치에서 이 워크플로, `tools/realhost/` 또는 `tools/desktop-smoke/`를 건드리는 푸시에서 실행되고, 그다음에는 커밋 메시지의 `[ci host]`, `[ci host-mac]`, `[ci host-ios]`, `[ci host-android]`에 따라 달라집니다. 수동으로도 실행할 수 있습니다 |

문서만 변경하는 푸시(`*.md`, `docs/`, `tools/showcase/`, `LICENSE`)는 이를 트리거하지 않으며, `[skip ci]`가 포함된 커밋 메시지도 마찬가지입니다.
macOS 머신은 Linux보다 높은 배율로 과금되므로, iOS 작업은 매번 실행되지는 않습니다.
Android 작업은 저장소에 Gradle 래퍼를 넣지 않습니다. 머신의 Gradle을 사용해 빈 디렉터리에 8.9 래퍼를 생성한 다음 그것을 사용합니다.

## 확인한 것과 확인하지 않은 것

확인함(Linux x86_64 데스크톱):

- 위 "데스크톱에서 빌드 및 테스트"의 `cargo` 명령.
- `include/taildesk_ffi.h`는 C11 컴파일러로 구문 검사를 했습니다.
- 패킷 형식, 입력 상태 머신, SPS 파싱, 좌표 변환, 다시 연결 간격, 디코더의 판단 로직, C API의 스레드 안전성에는 각각 단위 테스트가 있습니다.

커밋 기록은 저장소를 공개하기 전에 한 번 다시 작성했습니다. 첫 번째 커밋의 이메일 주소만 교체했으며 파일 내용은 바뀌지 않았습니다. 이 문서의 커밋 ID는 다시 작성한 뒤의 것입니다. 그 당시의 GitHub Actions 실행 기록은 삭제되어 웹에서 찾을 수 없습니다.

확인함(GitHub Actions, 2026-12-16, 실행 2회, 커밋 `e113796` 및 `d4666a9`):

- Android: `cargo ndk`가 NDK로 arm64-v8a와 x86_64용 `libtr_ffi.so`를 빌드했습니다. JNI 심벌 20개가 내보내지며, 이는 `NativeBridge.kt`의 `external fun` 선언 수와 같습니다.
  `testDebugUnitTest`의 테스트 68개가 통과했습니다. `assembleDebug`는 두 ABI용 `libtr_ffi.so`를 포함한 디버그 APK를 생성했습니다.
- iOS: XcodeGen 2.49.0이 `project.yml`을 읽을 수 있습니다. `TailDeskTests`의 테스트 27개가 Xcode 16.4에서 통과했습니다.
  `tr-ffi`가 `aarch64-apple-ios-sim`용 정적 라이브러리를 빌드했습니다. `TailDesk`가 시뮬레이터용으로 빌드 및 링크되었습니다(서명 없음).
  앱이 iPhone 시뮬레이터에서 시작되었고 15초 후에도 프로세스가 살아 있었습니다.
- Android 에뮬레이터(Android 14, API 34, x86_64): 디버그 APK가 설치되었고, `MainActivity`가 콜드 스타트에 성공해 포그라운드에 머물렀으며, 12초 후에도 프로세스가 살아 있었고, logcat에 FATAL이 없었습니다.

인터페이스 재설계 후 다시 확인함(GitHub Actions, 2026-12-16, 커밋 `0ca23d8`, 네 작업 모두 통과):

- Android: `testDebugUnitTest`의 테스트 79개가 통과했고, `assembleDebug`가 디버그 APK를 생성했습니다.
- iOS: `TailDeskTests`의 테스트 33개가 통과했고, `TailDesk`가 시뮬레이터용으로 빌드 및 링크되었습니다(서명 없음).
- 에뮬레이터와 시뮬레이터: 데모 인수를 사용해 여덟 개 화면(연결 페이지, 연결 실패 메시지, 연결 중, 다시 연결 중, 불안정, 원격 화면, 특수 키 줄, 설정)을 각각 한 번씩 열었습니다. 매번 프로세스가 살아 있었고, Android의 logcat에 FATAL이 없었습니다.
  이는 화면이 나타난다는 것만 확인합니다. 제스처와 키는 나중에 실제 호스트를 상대로 수행했습니다(아래).

앱을 번역한 후 다시 확인함(GitHub Actions, 2026-12-16, 커밋 `97fff0b`, 네 작업 모두 통과):

- Rust 코어. 각 플랫폼에서 여덟 개 언어의 문자열 카탈로그를 검사하는 `tools/l10n/check.py`를 포함합니다(모든 언어에서 같은 키와 같은 자리 표시자).
- Android: 단위 테스트가 통과했고 `assembleDebug`가 여덟 개 언어를 담은 디버그 APK를 생성했습니다.
- iOS: `TailDeskTests`가 통과했고, `TailDesk`가 시뮬레이터용으로 빌드 및 링크되었습니다(서명 없음).
- 에뮬레이터와 시뮬레이터: 여덟 개 화면을 다시 캡처했으며, 이번에는 인터페이스가 영어입니다.

실제 호스트에 연결함(GitHub Actions, 2026-12-16, `.github/workflows/real-host.yml`. 호스트는 업스트림 릴리스 페이지의 TailRemote v2.1.0 실행 파일이며, 내려받은 뒤 공식 게시된 SHA-256과 대조해 확인했습니다):

- Windows 머신의 호스트를 상대로 한 `desktop-smoke`(커밋 `c41fe0f`): Direct 모드로 연결했고 첫 H.264 키프레임을 수신했습니다(180145바이트, 로그에서 읽은 값).
  이후 실행(커밋 `a4fd058`)에서는 입력도 보냈습니다. 입력한 텍스트, 포인터 이동, 시작 버튼 클릭, Escape, 드래그, 오른쪽 클릭이 각각 호스트에서 적용되었습니다.
- 같은 macOS 머신의 호스트를 상대로 한 iOS 시뮬레이터(커밋 `00b1b8a`, `4298e48`, `53f491a`): 토큰 없는 `GET /api/status`는 401을 반환했습니다. 앱은 약 반 초 만에 "연결 중"에서 "연결됨"으로 바뀌었습니다.
  스크린샷에서 호스트의 데스크톱이 보입니다. 앱이 보낸 텍스트가 호스트의 문서에 나타났습니다(호스트 자체의 스크린샷에서 보임). 호스트의 상태에는 direct 세션 하나, 1024x768, 16 fps가 표시되었습니다(두 번째 실행).
  아무도 앞에 없는 머신에서 호스트가 화면을 캡처하고 입력을 보낼 수 있도록, 스크립트가 그 일회용 머신의 개인정보 보호 데이터베이스를 직접 수정했습니다(화면 기록, 손쉬운 사용). 자신의 Mac에서는 TailRemote의 안내에 설명된 대로 직접 허용하십시오.
- 그 호스트를 상대로 한 iOS 터치(커밋 `53f491a`, UI 테스트 `TouchOnRealHostTests`): 테스트가 앱에 터치를 주입했고, 테스트가 호스트에 연 모니터 창이 도착한 것을 기록했습니다.
  한 손가락으로 (30, 20) 포인트만큼 드래그하자 호스트의 포인터가 (+135, +90)만큼 움직였습니다. 탭은 왼쪽 클릭 한 번이 되었습니다. 두 손가락 탭은 맨 첫 제스처로 했을 때와 탭 뒤에 했을 때 모두 오른쪽 클릭 한 번이 되었습니다.
  길게 누른 뒤 드래그하자 18번의 이동 동안 왼쪽 버튼이 눌린 상태로 유지되었습니다. 두 손가락 팬은 스크롤 이벤트 32개가 되었습니다. 특수 키 줄의 Esc 키가 도착했습니다(키 코드 53). 화면 키보드로 입력한 문자 33개가 도착했습니다.
  두 손가락 터치는 XCTest의 이벤트 인터페이스를 통해 합성했습니다.
- 두 번째 머신의 호스트를 상대로 한 Android 에뮬레이터(커밋 `f577960`): 에뮬레이터(Android 14, API 34, x86_64)는 KVM이 있는 Linux 머신에서, 호스트는 Windows 머신에서 실행되었으며, 둘 사이의 WireGuard 터널로 연결되었습니다.
  앱은 4.9초 만에 연결되었고 호스트가 세션을 목록에 표시했습니다. 앱에서 보낸 텍스트가 호스트의 메모장에 나타났습니다. 스와이프는 호스트의 포인터를 움직였습니다. 포인터가 시작 버튼 위에 있을 때 탭하자 시작 메뉴가 열렸습니다.
  길게 누른 뒤 드래그하자 메모장 창이 이동했습니다. 화면 회전 후에도, 그리고 약 5분 뒤 실행이 끝날 때에도 앱은 여전히 연결되어 있었습니다. 연결을 끊은 뒤에는 세션이 호스트의 목록에서 사라졌습니다.
  터치는 `adb`로 주입했습니다.
  (그 이전의 다섯 차례 시도에서는 에뮬레이터를 호스트와 나란히 Windows 머신에서 실행했습니다. 표준 호스팅 Windows 머신에는 에뮬레이터용 하드웨어 가속이 없어 한 번도 부팅되지 않았습니다.)

확인하지 않음:

- **화면에 손가락이 닿은 적은 없습니다.** 위의 모든 터치는 테스트 도구가 에뮬레이터 또는 시뮬레이터에 주입한 것입니다.
- 실제 호스트를 상대로 한 Android: 두 손가락 스크롤과 두 손가락 오른쪽 클릭은 수행하지 않았습니다(`adb`의 input 명령은 두 손가락을 주입할 수 없습니다).
- 실제 호스트를 상대로 한 iOS: 휴대폰을 가로 모드로 둔 상태에서의 드래그는 측정하지 않았습니다(그때는 호스트 쪽 모니터가 이미 멈춘 뒤였습니다).
- Tailscale Serve(https) 모드는 시도해 보지 않았습니다. HTTPS 인증서가 켜진 실제 tailnet이 필요합니다. 실제 호스트를 상대로는 Direct 모드만 검증했습니다.
- 지연 시간과 프레임 드롭은 측정하지 않았습니다. 두 머신을 쓰는 실행은 가정용 또는 모바일 네트워크가 아니라 두 클라우드 머신 사이의 터널을 거칩니다.
- 실제 기기에서는 실행해 보지 않았습니다. 전환, 제스처 피드백, 햅틱 피드백이 부드러운지 실제로 사용해 본 사람은 없습니다.
- iOS: 기기 타깃(`aarch64-apple-ios`)용으로는 빌드하지 않았고 서명하지도 않았습니다. 링크 설정의 `-lresolv`는 불필요할 수 있습니다(`ios/README.md` 참조).
- Android: `libtr_ffi.so`가 16 KB 페이지 크기 정렬 요구 사항을 충족하는지는 확인하지 않았습니다. 릴리스 빌드나 서명은 하지 않았습니다.
- 끊어진 연결의 감지와 다시 연결: 판단을 내리는 순수 함수만 테스트했습니다. 실제 네트워크 중단을 상대로는 테스트하지 않았습니다.
- 호스트가 Linux일 때 텍스트를 키 입력으로 보내기: 매핑 테이블은 이 프로젝트가 직접 작성한 미국식 키보드 레이아웃이며 호스트를 상대로 검증하지 않았습니다.

## 언어

앱은 영어(기본값), 번체 중국어, 간체 중국어, 일본어, 한국어, 독일어, 스페인어, 프랑스어로 제공됩니다.
시스템 언어를 따르며(Android 13 이상에서는 앱별 언어 설정도 동작합니다), 앱 내 언어 전환 기능은 없습니다.
앱과 이 페이지들의 번역은 기계 번역으로 만들었으며 원어민의 검토를 거치지 않았습니다. 수정 제안을 환영합니다.
