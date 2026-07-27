# Salto — juego de movimiento para Android TV

Dos apps que trabajan juntas:

- **`tv/` — Salto TV** (APK para Android TV): muestra el juego, un pasillo de neón con obstáculos
  que vienen hacia vos. Tenés que **saltar**, **agacharte**, **moverte al costado**, **tirar una
  piña** o **quedarte en un pie** en el momento justo.
- **`phone/` — Salto** (APK para celular): es el sensor. Apoyás el celular apuntándote, la cámara
  te sigue el cuerpo, y manda a la tele lo que hacés más un video chico en vivo.

Se conectan solos por Wi-Fi: la tele muestra un código de 4 caracteres, lo escribís en el celular
y listo. No hay servidor ni nube: es una conexión directa entre los dos aparatos.

## Cómo se juega

1. Abrí **Salto TV** en la tele. Te muestra un código (ej. `GXG3`) y su dirección.
2. Abrí **Salto** en el celular, escribí el código y tocá CONECTAR. Si la red bloquea el
   descubrimiento automático, usá «Conectar por dirección» con lo que dice la tele.
3. Apoyá el celular parado, apuntándote, y **alejate 2 o 3 metros** para que te vea de la cabeza a
   los pies. La tele te dice «Te estoy viendo» cuando el cuerpo ya está enganchado.
4. **Levantá las dos manos** (o apretá OK en el control) para arrancar. Con ◀ ▶ del control
   cambiás de modo: `ARCADE` (infinito, se acelera) o las rutinas (`BOXEO BÁSICO`, `CALENTAMIENTO`).
5. Tenés 3 vidas. Cada movimiento a tiempo suma, y el combo multiplica hasta x5.

| Obstáculo | Qué tenés que hacer |
|---|---|
| Barra rosa abajo | Saltar |
| Viga celeste arriba | Agacharte |
| Pared naranja con flecha | Moverte al costado que indica |
| Caja verde | Tirarle una piña |
| Láser rojo en el piso | Pararte en un pie |

Sin celular: en la pantalla del código, apretá **OK** y la tele juega sola una demo (sirve para
ver cómo es y para probar la instalación).

## Instalar

Los APK están en la carpeta **[`apks/`](apks/)** de este repo (y también en
[Releases](../../releases/latest)):

- **Celular** → [salto-celular.apk](https://github.com/estebaninformatica/salto/raw/main/apks/salto-celular.apk)
- **Android TV** → [salto-tv.apk](https://github.com/estebaninformatica/salto/raw/main/apks/salto-tv.apk)

Desde el celular alcanza con abrir el link y tocar el archivo descargado. Para la tele, lo más
cómodo es mandárselo por `adb`:

```bash
adb connect <ip-de-la-tele>:5555      # o conectá la tele por USB
adb install -r apks/salto-tv.apk
adb install -r apks/salto-celular.apk # este va en el celular
```

En la tele también podés pasar el APK con un pendrive y abrirlo con cualquier explorador de
archivos (hay que permitir «fuentes desconocidas»).

## Compilar

Necesitás JDK 17 y el SDK de Android (API 34). `local.properties` apunta al SDK.

```bash
./gradlew :core:test                  # 30 tests de la lógica de juego y detección
./gradlew :tv:assembleDebug :phone:assembleDebug
```

Los APK salen en `tv/build/outputs/apk/debug/` y `phone/build/outputs/apk/debug/`.

Para una versión firmada de release, generá un keystore y agregá un `signingConfig` en
`tv/build.gradle.kts` y `phone/build.gradle.kts`; el proyecto no incluye claves.

## Cómo está armado

```
core/    Kotlin puro, sin Android: se puede testear con un reloj determinístico
  Pose.kt          33 puntos del cuerpo (layout BlazePose) + empaquetado para la red
  GestureEngine.kt cuerpo -> movimientos (salto, agachada, esquive, piña, un pie)
  Game.kt          obstáculos, ventanas de tiempo, puntaje, vidas, niveles
  CueTrack.kt      coreografías con tiempos: el enganche para las rutinas de YouTube
  PoseSim.kt       cuerpo sintético: tests y modo demo de la tele
  Protocol.kt      mensajes JSON entre celular y tele
phone/   CameraX + ML Kit Pose (modelo en el APK, funciona sin internet) + cliente WebSocket
tv/      Servidor WebSocket (Java-WebSocket) + mDNS + juego dibujado en Canvas + sonidos generados
```

Decisiones que importan:

- **La detección corre en el celular.** Manda movimientos ya reconocidos (unos pocos bytes) y
  cuadros de cuerpo a ~20/s: medido, ~10 kB/s. La tele no tiene que procesar imagen.
- **Todo se mide en «largos de torso».** Los umbrales no dependen de la distancia a la que estés ni
  de la resolución de la cámara; la pose neutra se re-aprende sola mientras estás quieto, así que
  no hay pantalla de calibración.
- **Cada movimiento dispara una sola vez.** Detector de flanco con histéresis: aguantar una
  agachada un segundo es *una* agachada, no treinta.
- **El juego compensa la latencia de la detección.** Los umbrales se cruzan ~165 ms antes de que
  termines el movimiento; `GameConfig.judgeOffsetMs` corrige eso, y `DetectionLatencyTest` verifica
  que la corrección siga siendo la correcta.
- **La tele le pone su propio reloj a cada movimiento que llega**: el reloj del celular no tiene
  relación con el de la tele, y en una LAN el salto son milisegundos.

## Lo que viene: rutinas con videos de YouTube

La pieza ya está hecha y probada. Un `CueTrack` es una coreografía con tiempos:

```json
{ "id": "boxeo", "title": "BOXEO", "youtubeId": "xxxxxxxxxxx", "durationMs": 62000,
  "cues": [ { "atMs": 4000, "kind": "CRATE" }, { "atMs": 6800, "kind": "HIGH_BAR" } ] }
```

`CueTrackSource` la convierte en obstáculos con el tiempo del video, y el mismo `GameEngine`
juzga los movimientos. Falta solo poner el reproductor de video atrás (ExoPlayer o el player de
YouTube) y usar su posición como reloj. Las rutinas de ejemplo están en
`tv/src/main/assets/rutinas.json` y se cargan solas al arrancar.

## Probado

- `core`: 30 tests, incluye una prueba end-to-end que pasa un cuerpo sintético por el detector,
  serializa a JSON, y lo juega (0 errados, ~6 de cada 10 perfectos) más una que mide el ancho de banda.
- Emuladores Android TV 34 y celular 34: emparejado por código, streaming de cuerpo y de video en
  vivo, partida completa, fin de juego, corte y reconexión del celular, cambio de modo, demo sin
  celular. Sin crashes.
- Lo que **no** se pudo probar acá: la detección con un cuerpo humano real frente a la cámara — el
  emulador no tiene una persona adelante. La cadena cámara → ML Kit → red quedó verificada, y los
  umbrales están calibrados contra un modelo de cuerpo, pero afinarlos con gente de verdad es el
  siguiente paso obvio.

## Herramienta de prueba

La app del celular acepta parámetros de arranque para automatizar:

```bash
adb shell am start -n com.salto.phone/.PhoneActivity \
  --es salto.code GXG3 --es salto.host 192.168.0.10 --ei salto.port 8787 --ez salto.sim true
```

`salto.sim true` usa un cuerpo simulado en vez de la cámara: sirve para probar la tele sin
levantarte.
