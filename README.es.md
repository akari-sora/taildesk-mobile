# TailDesk

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · Español · [Français](README.fr.md)

TailDesk es una aplicación para Android, iPhone y iPad que muestra la pantalla de tu propio ordenador y te permite controlarlo desde ahí.

En el ordenador tiene que funcionar [TailRemote](https://github.com/LewisOrton/tailremote), otro programa de código abierto para Mac, Windows y Linux. TailDesk solo se conecta a TailRemote: no a VNC, al Escritorio remoto de Windows ni a TeamViewer. Es para quien ya usa TailRemote, o quiere usarlo, y llega a su ordenador por [Tailscale](https://tailscale.com) o en la misma red local.

![La lista de ordenadores en un teléfono y una tableta, una sesión en vertical y en horizontal, y la fila de teclas](docs/showcase/android-0.3.0.png)

*Versión 0.3.0 en Android, en modo de demostración: la lista de ordenadores en un teléfono y una tableta, una sesión y la fila de teclas.*

## Qué hace

| | Android | iPhone, iPad |
| --- | --- | --- |
| El tacto funciona como un trackpad: mover, clic, clic derecho, arrastrar, desplazar, ampliar | sí | sí |
| El lápiz (S Pen, Apple Pencil) señala directamente; sin presión | sí | sí |
| Escribir en cualquier idioma; Esc, Ctrl, flechas, F1 a F12; Ctrl+Alt+Supr para Windows | sí | sí |
| Lista de tus ordenadores con su estado; despertar uno a través de otro | sí | sí |
| Teclado, ratón y panel táctil reales | sí | no |
| Lista de atajos, campo de contraseña, escribir el portapapeles tecla a tecla | sí | no |
| Copiar y pegar texto en ambos sentidos | sí | no |
| Oír el sonido del ordenador (al principio, desactivado) | sí | no |
| Archivos en ambos sentidos: fotos y archivos al ordenador, archivos copiados en el ordenador al teléfono | sí | no |
| Botones de atajo propios, un teclado de ordenador completo, botones en el borde negro junto a la imagen | sí | no |
| Toque directo (el puntero va donde tocas), solo ver, ventana pequeña sobre otras aplicaciones | sí | no |
| Elegir la pantalla | sí | solo la principal |
| Elegir fotogramas, velocidad de datos y tamaño de imagen | sí | no: 60 fps, hasta 25 Mbps |

Muestra un solo ordenador a la vez.

**Hasta dónde está probada:** la versión 0.3.0 se usó en un teléfono real (Galaxy Note9, Android 10) con un Mac real; el teclado, el ratón y el panel táctil se probaron en un emulador. La versión 0.4.0, con todo lo nuevo que trae, solo se probó en un emulador. Aún sin probar: un ordenador con Windows o Linux, una tableta, un teclado o ratón reales y un iPhone real. Los detalles están en [docs/TESTED.md](docs/TESTED.md) (en inglés).

## Instalar

**Android 9 o posterior**, 64 bits: descarga `TailDesk-0.4.1.apk` de las publicaciones (Releases) de este proyecto y ábrelo en el teléfono. Android te pedirá que permitas la instalación. La aplicación no está en ninguna tienda y no se actualiza sola. Después de la 0.3.2, cada publicación tiene dos archivos: `TailDesk-<versión>.apk` es el de los teléfonos y tabletas; `TailDesk-<versión>-x86_64.apk` es solo para emuladores y Chromebooks con procesador Intel o AMD. Para comprobar que el archivo es auténtico:

```sh
apksigner verify --print-certs TailDesk-0.4.1.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` forma parte del SDK de Android: `build-tools/<versión>/apksigner` en su carpeta.

**iPhone y iPad (iOS 15 o posterior):** no hay una aplicación lista. Necesitas un Mac con Xcode para [compilarla](ios/README.md) (en inglés).

## Conectar

1. Prepara TailRemote en el ordenador. En un Mac, permítele *Grabación de pantalla* y *Accesibilidad*.
2. Escribe en TailDesk la dirección que muestra TailRemote:
   - `https://…` pasa por Tailscale. Tailscale tiene que estar activado; no hay token.
   - `http://192.168.…:puerto` es la conexión directa (modo Direct). Escribe también el token que muestra TailRemote.
3. Toca *Conectar*. Desde entonces el ordenador aparece en *Mis dispositivos*. Una pulsación larga lo elimina.

Con el *Modo demo* puedes echar un vistazo sin ningún ordenador.

## Permisos y privacidad

- **Nadie mira.** Sin cuenta, sin publicidad, sin estadísticas, sin informes de fallos. No recibimos nada.
- **Permisos de Android:** internet; leer el estado de la red, para encontrar la dirección de Tailscale y del wifi; notificaciones, un servicio en primer plano y mantener despierto el procesador, para que una transferencia termine aunque salgas de la aplicación; almacenamiento, solo en Android 9, para guardar los archivos recibidos; y desde Android 16.1, recibir la tecla Win o ⌘ de un teclado real. **iOS** pide acceso a la red local cuando te conectas directamente.
- **En tu dispositivo** la aplicación guarda los nombres y direcciones de tus ordenadores, las direcciones de sus tarjetas de red para despertarlos y tus ajustes. Los tokens, la credencial de Tailscale y un número de dispositivo aleatorio se cifran con una clave del Android Keystore o están en el llavero de iOS. Android no incluye nada de esto en las copias de seguridad.
- **Al abrir la aplicación,** pregunta a cada ordenador de la lista si está en línea, sin enviar el token. Si Tailscale está apagado y algún ordenador de la lista lo necesita, la aplicación para Android pide a la de Tailscale que se conecte.
- **`http` no está cifrado.** El token viaja a la vista, igual que los archivos y el intercambio que prepara la imagen cifrada. Úsalo solo en una red de confianza o con una dirección de Tailscale. La aplicación para Android rechaza `http` salvo con direcciones privadas y de Tailscale.
- **«Importar desde Tailscale» es opcional.** Pregunta a `api.tailscale.com` por tus dispositivos con una credencial que creas tú, y solo cuando lo tocas.
- **El portapapeles** del teléfono solo se lee cuando tocas *Pegar* o *Escribir el portapapeles tecla a tecla*. El texto que copias en el ordenador solo pasa al teléfono cuando tocas *Copiar al teléfono*.
- **Los archivos** solo van a un ordenador cuando los eliges en la aplicación o los compartes con TailDesk. Los que copias en el ordenador se ofrecen, y solo pasan al teléfono cuando tocas *Guardar en el teléfono*. Quedan en *Download/TailDesk*.
- **Otros ordenadores:** tras conectarte por `https`, la aplicación para Android pregunta a ese ordenador por los demás equipos con TailRemote de tu red de Tailscale. Te dice cuántos hay; tú eliges cuáles añadir.

## Informar de un fallo

Abre una incidencia (issue) aquí y rellena el formulario. No publiques nunca un token y quita direcciones y nombres de las capturas. Problemas de seguridad: [SECURITY.md](SECURITY.md) (en inglés). Si quieres ayudar: [CONTRIBUTING.md](CONTRIBUTING.md) (en inglés).

## Compilar

`scripts/test.sh` ejecuta las pruebas y `scripts/build-android.sh` crea un APK. [docs/BUILDING.md](docs/BUILDING.md) (en inglés) parte de un ordenador vacío. Qué ha cambiado: [CHANGELOG.md](CHANGELOG.md) (en inglés).

## Licencia

[AGPL-3.0-only](LICENSE). De dónde viene el protocolo y las licencias de los componentes: [NOTICE.md](NOTICE.md) (en inglés).

Las traducciones de la aplicación y de esta página son automáticas. Las correcciones son bienvenidas.
