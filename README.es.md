# taildesk-mobile

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · Español · [Français](README.fr.md)

Un cliente móvil para hosts de TailRemote (protocolo comprobado hasta v2.3.1; sesiones con host real registradas con v2.1.0). El núcleo está escrito en Rust; Android (Kotlin) e iOS (Swift) tienen cada uno una capa fina encima.
La licencia es AGPL-3.0 (solo la versión 3, `AGPL-3.0-only`); el texto completo está en [LICENSE](LICENSE). Para saber de dónde procede el protocolo y otras notas, véase [NOTICE.md](NOTICE.md).

## Muestra

![TailDesk: el escritorio remoto del Mac en el simulador de iPhone en horizontal, el escritorio remoto de Windows en el emulador de Android y la pantalla del propio host Mac](docs/showcase/hero.png)

**Todas las pantallas de teléfono que aparecen abajo son capturas reales de un emulador o un simulador**, guardadas en una máquina de GitHub Actions con el propio comando de captura del emulador o del simulador, sin retocar su contenido
(las tomas en horizontal que se guardaron en orientación vertical se han girado para enderezarlas); los marcos, el fondo y los rótulos de las imágenes se compusieron con `tools/showcase/make_gallery.py`.

### Conectado a un host real

![TailDesk en el simulador de iOS conectado a TailRemote v2.1.0 en macOS: el escritorio remoto, texto escrito desde el teléfono, la ventana del lado del host que cuenta los eventos táctiles y, a la derecha, la pantalla del propio host](docs/showcase/real-session.png)

**iOS.** TailDesk en el simulador de iOS conectado en modo Direct a un host de TailRemote v2.1.0, ambos ejecutándose en la misma máquina macOS de GitHub Actions (commit `53f491a`, `.github/workflows/real-host.yml`).
El teléfono muestra el escritorio de ese Mac; el texto enviado desde el teléfono aparece en el documento abierto en el host, y la imagen de la derecha se tomó en el propio host.
Después, una prueba de interfaz inyectó toques en la app mientras una pequeña ventana de monitorización en el host contaba lo que llegaba: un arrastre con un dedo movió el puntero del host, un toque hizo un clic izquierdo, un toque con dos dedos hizo un clic derecho,
una pulsación larga seguida de un arrastre mantuvo pulsado el botón izquierdo, un arrastre con dos dedos produjo desplazamiento, y llegaron la tecla Esc y el texto del teclado.
El documento, la ventana de monitorización y el fondo de pantalla del escritorio los abrió y configuró el script de prueba.

![TailDesk en el emulador de Android conectado a TailRemote v2.1.0 en Windows: el escritorio remoto, texto escrito desde el teléfono en el Bloc de notas, el menú Inicio abierto con un toque y, a la derecha, la pantalla del propio host](docs/showcase/real-session-android.png)

**Android.** TailDesk en el emulador de Android (API 34, en una máquina Linux de GitHub Actions) conectado en modo Direct a un host de TailRemote v2.1.0 en una segunda máquina con Windows,
a través de un túnel WireGuard que el workflow establece entre las dos (commit `f577960`).
Se conectó en unos cinco segundos. El texto enviado desde el teléfono apareció en el Bloc de notas del host, un deslizamiento movió el puntero del host, un toque abrió el menú Inicio, una pulsación larga seguida de un arrastre movió una ventana,
y la conexión se mantuvo durante una rotación y hasta el final de la ejecución (unos cinco minutos).

Lo que esto no cubre: los toques los inyectaron herramientas de prueba, no los hizo un dedo; no se ejercitaron los gestos con dos dedos en Android ni el arrastre con el iPhone en horizontal;
el modo Tailscale Serve y un teléfono físico no se han probado (véase «Qué se comprobó y qué no» más abajo).

### Android

![Ocho pantallas de Android: la página de conexión, un mensaje de fallo de conexión, Conectando, Reconectando, Inestable, la pantalla remota, la fila de teclas especiales, Ajustes](docs/showcase/android-screens.png)

Emulador de Android 14 (API 34, x86_64), el APK de depuración del commit `97fff0b`.
Las marcadas con «Pantalla de demo» en la esquina son el modo demo integrado de la app: el patrón de prueba lo dibuja localmente la propia app, nada pasa por la red y no se envía ninguna entrada.
Los estados Conectando, Reconectando e Inestable también los activa directamente el modo demo para mostrar el diseño; no son una conexión real en curso.

### iOS

![Ocho pantallas de iOS: la página de conexión, un mensaje de fallo de conexión, Conectando, Reconectando, Inestable, la pantalla remota, la fila de teclas especiales, Ajustes](docs/showcase/ios-screens.png)

Simulador de iPhone (Xcode 16.4), una compilación sin firmar del commit `97fff0b`. Este conjunto también es el modo demo; las pantallas de la conexión a un host real están en la sección anterior.

### Horizontal

![El escritorio remoto del Mac con el iPhone en horizontal y el escritorio remoto de Windows con el teléfono Android en horizontal (ambos capturados mientras estaban conectados a un host real)](docs/showcase/landscape.png)

Las mismas conexiones que arriba; cada teléfono se giró a horizontal después de conectar.

### Pase de diapositivas

![Un pase de diapositivas del mismo conjunto de capturas](docs/showcase/tour.gif)

Es un pase de diapositivas hecho uniendo una tras otra las **capturas fijas** del modo demo. **No es una grabación de pantalla**; aquí no se ven las animaciones de transición ni de gestos.

### Fluidez (mediciones aproximadas en el emulador y el simulador)

| Elemento | Emulador de Android | Simulador de iOS |
|---|---|---|
| Arranque en frío hasta la primera pantalla, tres ejecuciones | 4014, 2828, 2358 ms (TotalTime de `am start -W`) | 300, 341, 301 ms (del inicio del proceso al primer fotograma) |
| Tiempo de fotograma en modo demo | 91 fotogramas, mediana 109 ms, percentil 90 150 ms (`dumpsys gfxinfo`, con la pantalla deslizada mediante comandos entre medias) | 250 fotogramas cada vez, media 16.67 ms, 0 fotogramas por encima de 25 ms (intervalo entre las llamadas de retorno de refresco de pantalla) |

Estas cifras son **solo una orientación aproximada**: el emulador de Android no tenía GPU y renderizaba por software, así que la lentitud medida no puede atribuirse ni a la app ni al emulador; el simulador de iOS se ejecutó en un Mac en la nube y no representa a un teléfono.
Lo que se midió es el modo demo (un patrón dibujado localmente), **no la ruta real de decodificación de vídeo**. La latencia y los fotogramas perdidos en un teléfono físico y con un host real no se han medido.
Las cifras proceden de la ejecución de GitHub Actions del commit `0ca23d8`.

### Salida de las pruebas

La salida literal de `cargo test --workspace` en Linux x86_64 está en [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt) (95 pruebas superadas, en el commit `53f491a`).

## Contenido

| Ruta | Contenido |
|---|---|
| `crates/tr-proto` | Tipos para la señalización HTTP, el formato de los paquetes de entrada, el análisis de unidades de acceso H.264/HEVC y de SPS, la conversión de coordenadas de pantalla, los intervalos de reconexión |
| `crates/tr-input` | Máquinas de estados para la entrada de puntero, rueda de desplazamiento, teclado y texto |
| `crates/tr-rtc` | La sesión WebRTC, escrita con `str0m` 0.26.0, en un único hilo de E/S |
| `crates/tr-ffi` | La API de C para iOS (`include/taildesk_ffi.h`), y los puntos de entrada JNI y la decodificación con MediaCodec para Android |
| `tools/desktop-smoke` | Una herramienta de línea de comandos que ejecuta una conexión contra un host desde el escritorio |
| `android/` | Código fuente de la app de Android y sus archivos de configuración de Gradle (`*.gradle.kts`; no hay Gradle wrapper). Véase [android/README.md](android/README.md) |
| `ios/` | Código fuente de la app de iOS y la descripción de proyecto de XcodeGen `project.yml` (no hay `.xcodeproj`; genéralo con XcodeGen). Véase [ios/README.md](ios/README.md) |

Las apps de ambas plataformas se han compilado en GitHub Actions (véase «Compilaciones en la nube» más abajo) y no se han ejecutado en un dispositivo físico. El emulador de Android, el simulador de iOS y `desktop-smoke` se han conectado cada uno a un host real (véase «Qué se comprobó y qué no» más abajo).

`tr-ffi` produce tanto una biblioteca dinámica como una estática (`crate-type = ["cdylib", "staticlib"]`): Android usa `libtr_ffi.so`;
en el directorio de salida de iOS, `libtr_ffi.dylib` y `libtr_ffi.a` están uno junto al otro, por lo que `ios/project.yml` enlaza el `.a` por su ruta completa en lugar de usar `-ltr_ffi`.

## Compilar y probar en el escritorio

Requiere Rust 1.89 o posterior y un compilador de C (el motivo está en «Backend criptográfico» más abajo).

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

Códigos de salida de `desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]`:
0 se recibió al menos un fotograma clave; 1 falló un paso anterior a la conexión; 2 error del motor; 3 ningún fotograma clave; 4 la conexión se cortó.
`kill-held-input` termina de forma abrupta a propósito y siempre devuelve 0. El código de salida 0 no significa que el comportamiento que cada modo pretende ejercitar sea correcto; eso hay que comprobarlo en el lado del host.

## Backend criptográfico

El workspace usa la característica `rust-crypto` de `str0m`. Esta configuración sigue compilando C y ensamblador:

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` activa la característica `rcgen` de `dimpl`, y la característica `rcgen` de `dimpl` arrastra su característica `aws-lc-rs`.
Por eso compilar para Android necesita la cadena de herramientas del NDK (`aarch64-linux-android-clang`); sin ella la compilación se detiene en el script de compilación de `aws-lc-sys`.

`cargo tree` muestra que, con la característica `apple-crypto` de `str0m` en su lugar, `aws-lc-sys` no está en el grafo de dependencias.
Solo se examinó el grafo de dependencias; no se compiló nada. El script de compilación de `str0m-apple-crypto` usa la cadena de herramientas de Swift. Por ahora el workspace no ha cambiado a ella.

## Compilaciones en la nube

`.github/workflows/ci.yml` compila en GitHub Actions, así que no necesitas un Mac propio ni el SDK de Android:

| Trabajo | Máquina | Qué hace | Cuándo se ejecuta |
|---|---|---|---|
| Núcleo en Rust | Linux | Compilación, pruebas, `host-typecheck` y una comprobación con la versión mínima declarada en `rust-version` | En cada push |
| Android | Linux | Compila `libtr_ffi.so` con el NDK (arm64-v8a, x86_64); Gradle ejecuta las pruebas unitarias y ensambla el APK de depuración | En cada push |
| Capturas del emulador de Android | Linux | Instala el APK en el emulador, captura cada pantalla usando los argumentos de demo y mide de forma aproximada el tiempo de arranque y el tiempo de fotograma | Se activa manualmente, o cuando el mensaje del commit contiene `[ci shot]` |
| iOS | macOS | XcodeGen genera el proyecto, ejecuta las pruebas unitarias, compila la biblioteca estática de Rust, compila la app para el simulador (sin firmar), captura cada pantalla usando los argumentos de demo y mide de forma aproximada el tiempo de arranque y el tiempo de fotograma | Se activa manualmente, o cuando el mensaje del commit contiene `[ci ios]` |
| Conexión a un host real (`real-host.yml`) | Windows, Linux, macOS | Descarga el host de TailRemote v2.1.0 y lo ejecuta en una máquina Windows o macOS. `desktop-smoke` y el simulador de iOS se conectan en esa misma máquina; el emulador de Android se ejecuta en una segunda máquina, con Linux (entre las máquinas alojadas, las de Linux tienen la aceleración por hardware que necesita el emulador), y llega al host de Windows a través de un túnel WireGuard establecido entre las dos. Se conecta en modo Direct, maneja la entrada táctil y de teclado, y toma capturas de pantalla | Pushes en ramas distintas de main que tocan este workflow, `tools/realhost/` o `tools/desktop-smoke/`, y después según `[ci host]`, `[ci host-mac]`, `[ci host-ios]`, `[ci host-android]` en el mensaje del commit; también se puede ejecutar manualmente |

Los pushes que solo cambian documentación (`*.md`, `docs/`, `tools/showcase/`, `LICENSE`) no lo activan; tampoco un mensaje de commit que contenga `[skip ci]`.
Las máquinas macOS se facturan con un multiplicador más alto que las de Linux, por lo que el trabajo de iOS no se ejecuta siempre.
El trabajo de Android no pone un Gradle wrapper en el repositorio: usa el Gradle de la máquina para generar un wrapper 8.9 en un directorio vacío y luego usa ese.

## Qué se comprobó y qué no

Comprobado (escritorio Linux x86_64):

- Los comandos `cargo` de «Compilar y probar en el escritorio», más arriba.
- `include/taildesk_ffi.h` se comprobó sintácticamente con un compilador de C11.
- El formato de los paquetes, las máquinas de estados de entrada, el análisis de SPS, la conversión de coordenadas, los intervalos de reconexión, la lógica de decisión del decodificador y la seguridad entre hilos de la API de C tienen cada uno pruebas unitarias.

El historial de commits se reescribió una vez antes de hacer público el repositorio: solo se sustituyó la dirección de correo electrónico del primer commit, y el contenido de los archivos no cambió. Los ID de commit de este documento son los posteriores a la reescritura; los registros de las ejecuciones de GitHub Actions de aquel momento se han eliminado y no se pueden encontrar en la web.

Comprobado (GitHub Actions, 2026-12-16, dos ejecuciones, para los commits `e113796` y `d4666a9`):

- Android: `cargo ndk` compiló `libtr_ffi.so` para arm64-v8a y x86_64 con el NDK; se exportan 20 símbolos JNI, el mismo número que las declaraciones `external fun` de `NativeBridge.kt`;
  las 68 pruebas de `testDebugUnitTest` se superaron; `assembleDebug` produjo un APK de depuración que contiene `libtr_ffi.so` para ambas ABI.
- iOS: XcodeGen 2.49.0 puede leer `project.yml`; las 27 pruebas de `TailDeskTests` se superaron en Xcode 16.4;
  `tr-ffi` compiló una biblioteca estática para `aarch64-apple-ios-sim`; `TailDesk` se compiló y enlazó para el simulador (sin firmar);
  la app arrancó en un simulador de iPhone y su proceso seguía vivo después de 15 segundos.
- Emulador de Android (Android 14, API 34, x86_64): el APK de depuración se instaló, `MainActivity` arrancó en frío correctamente y permaneció en primer plano, el proceso seguía vivo después de 12 segundos y no había ningún FATAL en logcat.

Comprobado de nuevo tras el rediseño de la interfaz (GitHub Actions, 2026-12-16, commit `0ca23d8`, los cuatro trabajos se superaron):

- Android: las 79 pruebas de `testDebugUnitTest` se superaron, y `assembleDebug` produjo un APK de depuración.
- iOS: las 33 pruebas de `TailDeskTests` se superaron, y `TailDesk` se compiló y enlazó para el simulador (sin firmar).
- El emulador y el simulador: usando los argumentos de demo, cada una de las ocho pantallas (la página de conexión, un mensaje de fallo de conexión, Conectando, Reconectando, Inestable, la pantalla remota, la fila de teclas especiales, Ajustes) se abrió una vez; el proceso seguía vivo todas las veces y no había ningún FATAL en el logcat de Android.
  Esto solo confirma que las pantallas aparecen; los gestos y las teclas se ejercitaron más tarde, contra un host real (más abajo).

Comprobado de nuevo tras traducir las apps (GitHub Actions, 2026-12-16, commit `97fff0b`, los cuatro trabajos se superaron):

- Núcleo en Rust, incluido `tools/l10n/check.py`, que comprueba los catálogos de cadenas de los ocho idiomas en cada plataforma (las mismas claves y los mismos marcadores de posición en todos los idiomas).
- Android: las pruebas unitarias se superaron y `assembleDebug` produjo un APK de depuración con los ocho idiomas.
- iOS: `TailDeskTests` se superó, y `TailDesk` se compiló y enlazó para el simulador (sin firmar).
- El emulador y el simulador: las ocho pantallas se capturaron de nuevo, ahora con la interfaz en inglés.

Conectado a un host real (GitHub Actions, 2026-12-16, `.github/workflows/real-host.yml`; el host es el ejecutable de TailRemote v2.1.0 de la página de versiones del proyecto upstream, comprobado tras la descarga con el SHA-256 publicado oficialmente):

- `desktop-smoke` contra el host en una máquina Windows (commit `c41fe0f`): se conectó en modo Direct y recibió el primer fotograma clave H.264 (180145 bytes, según se lee en el registro).
  Una ejecución posterior (commit `a4fd058`) también envió entrada: el texto escrito, los movimientos del puntero, un clic en el botón Inicio, Escape, un arrastre y un clic derecho surtieron efecto cada uno en el host.
- El simulador de iOS contra el host en la misma máquina macOS (commits `00b1b8a`, `4298e48` y `53f491a`): `GET /api/status` sin token devolvió 401; la app pasó de «Conectando» a «Conectado» en aproximadamente medio segundo;
  el escritorio del host se ve en la captura; el texto enviado por la app apareció en el documento del host (visible en la captura del propio host); el estado del host mostraba una sesión directa, 1024x768, 16 fps (segunda ejecución).
  Para que el host pudiera capturar la pantalla y enviar entrada en una máquina sin nadie delante, el script editó directamente la base de datos de privacidad de esa máquina desechable (Grabación de pantalla, Accesibilidad); en tu propio Mac, concede estos permisos a mano como describen las instrucciones de TailRemote.
- Toques en iOS contra ese host (commit `53f491a`, la prueba de interfaz `TouchOnRealHostTests`): la prueba inyectó toques en la app, y una ventana de monitorización que la prueba abrió en el host registró lo que llegaba.
  Un arrastre con un dedo de (30, 20) puntos movió el puntero del host (+135, +90); un toque dio un clic izquierdo; un toque con dos dedos dio un clic derecho, tanto como primer gesto de todos como después de un toque;
  una pulsación larga seguida de un arrastre mantuvo el botón izquierdo pulsado durante 18 movimientos; un arrastre con dos dedos dio 32 eventos de desplazamiento; llegó la tecla Esc de la fila de teclas especiales (código de tecla 53); llegaron 33 caracteres escritos en el teclado en pantalla.
  Los toques con dos dedos se sintetizaron mediante la interfaz de eventos de XCTest.
- El emulador de Android contra el host en una segunda máquina (commit `f577960`): el emulador (Android 14, API 34, x86_64) se ejecutó en una máquina Linux con KVM y el host en una máquina Windows, unidas por un túnel WireGuard entre las dos.
  La app se conectó en 4.9 segundos y el host listó la sesión; el texto enviado desde la app apareció en el Bloc de notas del host; un deslizamiento movió el puntero del host; un toque con el puntero sobre el botón Inicio abrió el menú Inicio;
  una pulsación larga seguida de un arrastre movió la ventana del Bloc de notas; la app seguía conectada después de una rotación y al final de la ejecución, unos cinco minutos más tarde; tras desconectar, la sesión había desaparecido de la lista del host.
  Los toques se inyectaron con `adb`.
  (Cinco intentos anteriores ejecutaron el emulador en la máquina Windows junto al host; las máquinas Windows alojadas estándar no tienen aceleración por hardware para él, y nunca llegó a arrancar.)

No comprobado:

- **Ningún dedo ha tocado la pantalla.** Todos los toques anteriores los inyectó una herramienta de prueba en un emulador o un simulador.
- Android contra un host real: no se ejercitaron el desplazamiento con dos dedos ni el clic derecho con dos dedos (el comando de entrada de `adb` no puede inyectar dos dedos).
- iOS contra un host real: no se midió el arrastre con el teléfono en horizontal (para entonces el monitor del lado del host ya se había detenido).
- El modo Tailscale Serve (https) no se ha probado; necesita una tailnet real con los certificados HTTPS activados. Contra un host real solo se ha verificado el modo Direct.
- La latencia y los fotogramas perdidos no se han medido. La ejecución con dos máquinas pasa por un túnel entre dos máquinas en la nube, no por una red doméstica o móvil.
- No se ha ejecutado en un dispositivo físico. Nadie lo ha usado realmente para ver si las transiciones, la respuesta a los gestos y la respuesta háptica son fluidas.
- iOS: no se ha compilado para el destino de dispositivo (`aarch64-apple-ios`) y no se ha firmado. `-lresolv` en los ajustes de enlazado puede ser innecesario (véase `ios/README.md`).
- Android: no se ha comprobado si `libtr_ffi.so` cumple el requisito de alineación de tamaño de página de 16 KB; no se ha hecho ninguna compilación de release ni firma.
- Detectar una conexión caída y reconectar: solo se probaron las funciones puras que toman la decisión; no se probó contra una interrupción real de la red.
- Enviar texto como pulsaciones de teclas cuando el host es Linux: la tabla de correspondencias es una distribución de teclado de EE. UU. escrita por este mismo proyecto y no se ha verificado contra un host.

## Idiomas

Las apps se distribuyen en inglés (predeterminado), chino tradicional, chino simplificado, japonés, coreano, alemán, español y francés.
Siguen el idioma del sistema (en Android 13 y posteriores también funciona el ajuste de idioma por app); no hay un selector de idioma dentro de la app.
Las traducciones de las apps y de estas páginas se hicieron por máquina y no han sido revisadas por hablantes nativos; las correcciones son bienvenidas.
