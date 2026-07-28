# Salto — juego de movimiento para Android TV

La tele muestra un pasillo de neón con obstáculos que vienen hacia vos. Tenés que **saltar**,
**agacharte**, **moverte al costado**, **tirar una piña** o **quedarte en un pie** en el momento
justo. El celular es el sensor: te mira con la cámara, te sigue el cuerpo y le cuenta a la tele lo
que estás haciendo.

En la tele se instala un APK. **En el celular hay dos formas, y una no necesita instalar nada:**

| | Cómo entrás | Cuándo conviene |
|---|---|---|
| **Navegador** | Escaneás el QR de la tele y jugás | Es lo más rápido, y para que juegue cualquiera que venga a tu casa |
| **App** | Instalás `salto-celular.apk` y ponés el código de 4 caracteres | Anda un poco más fino y no depende del navegador |

No hay servidor ni nube: los dos aparatos hablan directo por tu Wi-Fi.

## Modos

| Modo | De qué se trata |
|---|---|
| **ARCADE** | El infinito: barras, frutas, bombas y estrellas cada vez más rápido |
| **BOMBITA** | El laberinto. **Marchás en el lugar y tu personaje camina; girás el cuerpo y él dobla; tirás una piña y deja una bomba.** Rompé cajas, volá enemigos y no te quedes al lado de tu propia bomba |
| **DESAFÍO DEL DÍA** | El mismo recorrido para todos, hoy. Mañana cambia: sirve para competir de verdad |
| **DUELO** | Dos jugadores, un turno cada uno, el mismo recorrido. Gana el que más puntos hace |
| **RUTINAS** | Coreografías con tiempos (`FRUTAS Y BOMBAS`, `BOXEO BÁSICO`, `CALENTAMIENTO`) |

Cada partida termina con una **medalla de D a S** según cómo te fue, y el puntaje entra en los
**récords con tu nombre** (el celular lo pregunta una sola vez). Los récords son por modo, así que
cada uno tiene su tabla.

En el menú te movés con ◀ ▶ del control **o girando el cuerpo**, y entrás con OK **o levantando las
manos**: se puede jugar entero sin tocar el control.

## Cómo se juega

1. Abrí **Salto TV** en la tele. Muestra un QR, la dirección escrita (`http://…:8080`), un código de
   4 caracteres y el estado del servidor.
2. **Con el navegador:** apuntá la cámara del celular al QR (o escribí esa dirección a mano). Se abre
   una página que dice **«La tele te escucha ✓»** — si la ves, la red está bien. Tocá **EMPEZAR A
   JUGAR**: ahí sí Chrome avisa *«Tu conexión no es privada»*, tocá **Avanzado → Continuar** y dale
   permiso a la cámara.
   **Con la app:** abrí «Salto», escribí el código y tocá CONECTAR.
3. Apoyá el celular parado, apuntándote, y **alejate 2 o 3 metros** para que te vea de la cabeza a
   los pies. La tele dice «Te estoy viendo» cuando el cuerpo está enganchado.
4. **Levantá las dos manos** (o apretá OK en el control) para arrancar. Con ◀ ▶ del control cambiás
   de modo: `ARCADE` (infinito, se acelera) o las rutinas (`BOXEO BÁSICO`, `CALENTAMIENTO`).
5. Tenés 3 vidas. Cada movimiento a tiempo suma, y el combo multiplica hasta x5.

| Qué viene | Qué tenés que hacer |
|---|---|
| Barra rosa abajo | Saltar |
| Viga celeste arriba | Agacharte |
| Pared naranja con flecha | Moverte al costado que indica |
| Fruta | Piña — y si dice IZQ o DER, con esa mano |
| **Bomba** | **Nada: dejala pasar.** Si le pegás, perdés una vida |
| Estrella | Manos arriba para agarrarla: vale el triple |
| Láser rojo en el piso | Pararte en un pie |

Tenés 4 vidas, el combo multiplica hasta x5, y el juego se acelera de a poco. Con **▲ del control**
prendés y apagás la música.

Sin celular: en la pantalla del código apretá **OK** y la tele juega sola una demo.

## Instalar

Los APK están en [`apks/`](apks/) y en [Releases](../../releases/latest):

- **Android TV** → [salto-tv.apk](https://github.com/estebaninformatica/salto/raw/main/apks/salto-tv.apk)
- **Celular** (opcional, si no querés usar el navegador) →
  [salto-celular.apk](https://github.com/estebaninformatica/salto/raw/main/apks/salto-celular.apk)

En la tele, lo más cómodo es `adb`:

```bash
adb connect <ip-de-la-tele>:5555      # o conectá la tele por USB
adb install -r apks/salto-tv.apk
adb install -r apks/salto-celular.apk # este va en el celular
```

Para habilitar `adb` en la tele: Ajustes → Información → tocá 7 veces «Compilación» → Opciones de
desarrollador → «Depuración por red». También sirve pasar el APK por pendrive.

## Compilar

Necesitás JDK 17 y el SDK de Android (API 34). `local.properties` apunta al SDK.

```bash
./gradlew :core:test                  # 30 tests de la lógica de juego y detección
./gradlew :tv:assembleDebug :phone:assembleDebug
```

Los APK salen en `tv/build/outputs/apk/debug/` y `phone/build/outputs/apk/debug/`. Para una versión
firmada de release, generá un keystore y agregá un `signingConfig`; el proyecto no incluye claves.

## Cómo está armado

```
core/    Kotlin puro, sin Android: se puede testear con un reloj determinístico
  Pose.kt          33 puntos del cuerpo (layout BlazePose) + empaquetado para la red
  GestureEngine.kt cuerpo -> movimientos (salto, agachada, esquive, piña, un pie)
  Game.kt          obstáculos, ventanas de tiempo, puntaje, vidas, niveles
  MazeGame.kt      BOMBITA: grilla, bombas, fuego encadenado, enemigos (todo testeado)
  CueTrack.kt      coreografías con tiempos: el enganche para las rutinas de YouTube
  PoseSim.kt       cuerpo sintético: tests y modo demo de la tele
  Soundtrack.kt    la música, sintetizada en código (y testeada)
  Protocol.kt      mensajes JSON entre celular y tele
phone/   App nativa: CameraX + ML Kit Pose (modelo en el APK) + cliente WebSocket
tv/      Servidor WebSocket + mDNS + juego en Canvas + sonidos generados en código
  assets/web/      El cliente del navegador que la tele sirve por HTTPS (MediaPipe incluido)
tools/   web-client-check.mjs: prueba el camino del navegador sin navegador
```

Decisiones que importan:

- **BOMBITA se maneja como se mueve el personaje**: marchar en el lugar (el motor mide la cadencia
  de los tobillos), girar el cuerpo (los hombros se angostan al girar y la nariz se corre: eso da
  el sentido) y tirar una piña. Volante de tanque en vez de «inclinate para ir a la izquierda»,
  porque con cuatro direcciones en una grilla inclinarse no puede expresar «abajo».
- **La app nativa detecta en el celular; el navegador solo manda los puntos del cuerpo** y la
  detección corre en la tele. Es el mismo `GestureEngine` de Kotlin en los dos casos: una sola
  implementación de las reglas en vez de una en Kotlin y una copia en JavaScript que se despega.
- **Todo se mide en «largos de torso».** Los umbrales no dependen de la distancia a la que estés ni
  de la resolución de la cámara; la pose neutra se re-aprende sola mientras estás quieto, así que no
  hay pantalla de calibración.
- **Cada movimiento dispara una sola vez.** Detector de flanco con histéresis: aguantar una agachada
  un segundo es *una* agachada, no treinta.
- **El juego compensa la latencia de la detección.** Los umbrales se cruzan ~165 ms antes de que
  termines el movimiento; `GameConfig.judgeOffsetMs` corrige eso y `DetectionLatencyTest` verifica
  que la corrección siga siendo la correcta.
- **La tele le pone su propio reloj a cada movimiento que llega**: el reloj del celular no tiene
  relación con el de la tele, y en una LAN el salto son milisegundos.
- **El navegador manda solo los 15 puntos que el juego mira** (cabeza, brazos, cadera, piernas,
  pies): 271 bytes por cuadro en vez de 1200. En un teléfono modesto eso es la diferencia entre que
  el control se sienta instantáneo y que se sienta con retardo.
- **Si el enlace se atrasa, se tiran cuadros en vez de encolarlos.** Lo que importa es el cuadro más
  fresco, no la cola: primero se corta la miniatura de video, después los cuadros de cuerpo.
- **Las ventanas de tiempo están hechas para una persona en un living**, no para el cuerpo sintético
  de los tests: una cámara de celular va a 15-25 cuadros por segundo y un salto son unos pocos
  cuadros. Además el salto se puede resolver *estando en el aire* en el momento justo, no solo con
  el evento detectado — nadie se queda flotando por accidente.
- **La música se sintetiza en el aparato** la primera vez (dos loops sobre los mismos acordes, uno
  para los menús y otro para jugar, que se acelera un poco con el nivel). Cero archivos de audio en
  el APK y se afina editando números.

## Si el celular no encuentra la tele

La tele abre cuatro puertas y muestra en pantalla cuál agarró cada una:

| Puerta | Para qué |
|---|---|
| `http://<tele>:8080` | La página de entrada, sin candado. **Es la prueba de fuego**: si abre, la red está bien |
| `https://<tele>:8443` | El cliente con cámara (necesita candado para que el navegador la preste) |
| `ws://<tele>:8787` | La app nativa |
| UDP 45457 | Para que el celular la encuentre sin que escribas nada |

Los puertos **se corren si están ocupados** — los aparatos con Chromecast adentro ya usan el 8443
para Cast — y por eso el número real viaja en el QR, en la respuesta del descubrimiento y en la
pantalla. Si la dirección de la tele no abre en el navegador del celular, el problema es la red
(redes separadas para invitados, aislamiento entre clientes del Wi-Fi, o el celular en datos móviles
en vez de Wi-Fi), no la app.

El descubrimiento va por **broadcast UDP** además de mDNS, porque muchos routers hogareños filtran
multicast y entonces mDNS solo no encuentra nada.

## Por qué el navegador avisa «la conexión no es privada»

Los navegadores solo le dan la cámara a una página en **contexto seguro**, o sea HTTPS. La tele es un
aparato con IP privada en tu casa, y para una IP privada **ninguna autoridad emite certificados**.
Así que la tele sirve la página con un certificado propio y el navegador avisa una vez.

Ese certificado **no autentica nada**: se genera al compilar (`generateLanCert` en
`tv/build.gradle.kts`, nunca se commitea) y viaja dentro del APK, así que cualquiera que tenga el APK
tiene la clave. Está solo para cumplir la regla del contexto seguro y cifrar el salto. **Lo que
prueba que estás hablando con tu tele es el código de 4 caracteres**, que la tele muestra en pantalla
y valida en cada conexión.

Las alternativas eran peores: una página en HTTPS público no puede abrir un WebSocket a tu LAN
(contenido mixto), y hacerlo con WebRTC obliga a poner un servidor de señalización en la nube — se
perdía el «no sale nada a internet» que hoy tiene el proyecto.

## Lo que viene: rutinas con videos de YouTube

La pieza ya está hecha y probada. Un `CueTrack` es una coreografía con tiempos:

```json
{ "id": "boxeo", "title": "BOXEO", "youtubeId": "xxxxxxxxxxx", "durationMs": 62000,
  "cues": [ { "atMs": 4000, "kind": "CRATE" }, { "atMs": 6800, "kind": "HIGH_BAR" } ] }
```

`CueTrackSource` la convierte en obstáculos con el tiempo del video y el mismo `GameEngine` juzga los
movimientos. Falta poner el reproductor atrás (ExoPlayer o el player de YouTube) y usar su posición
como reloj. Las rutinas de ejemplo están en `tv/src/main/assets/rutinas.json`.

## Probado

- `core`: 30 tests, incluye una prueba end-to-end que pasa un cuerpo sintético por el detector, lo
  serializa a JSON y lo juega (0 errados, ~6 de cada 10 perfectos), más una que mide el ancho de
  banda y otra que verifica la latencia de detección.
- **BOMBITA** manejado desde la terminal con `node tools/bombita-check.mjs <CÓDIGO>`: elige el modo
  girando el cuerpo, entra con las manos arriba, y después marcha, dobla y pone bombas — todo a
  partir de puntos crudos, pasando por el motor de gestos de la tele.
- **Contenido y dibujo** en el emulador: frutas con la mano que corresponde, bombas que hay que
  dejar pasar, estrellas de bonus, puntajes que saltan, barra de combo, cielo con estrellas y luna.
- **App nativa**, emuladores Android TV 34 + celular 34: emparejado por código, streaming de cuerpo y
  de video en vivo, partida completa, fin de juego, corte y reconexión del celular, cambio de modo,
  demo sin celular.
- **Navegador**, Chrome en Android 14: la página carga desde la tele por HTTPS, el contexto es
  seguro, `getUserMedia` entrega la cámara frontal (480x640), el WebSocket seguro conecta con el
  mismo certificado, y MediaPipe se inicializa con el modelo que sirve la tele. El video en vivo
  del recuadro llega a la tele y se dibuja (verificado con Chrome de escritorio y cámara falsa).
- **Camino completo del navegador** con `node tools/web-client-check.mjs <CÓDIGO>`: empareja, la tele
  detecta «manos arriba» desde los puntos crudos y arranca la partida, juzga los movimientos
  (PERFECTO de 220 puntos) y devuelve el feedback. Sin crashes en ninguno de los dos lados.
- Lo que **no** se pudo probar acá: la detección con una persona real frente a la cámara — no hay
  nadie adelante de un emulador. La cadena cámara → detector → red está verificada en las dos
  variantes, y los umbrales están calibrados contra un modelo de cuerpo, pero afinarlos con gente de
  verdad es el próximo paso.

## Herramientas de prueba

La app del celular acepta parámetros de arranque:

```bash
adb shell am start -n com.salto.phone/.PhoneActivity \
  --es salto.code GXG3 --es salto.host 192.168.0.10 --ei salto.port 8787 --ez salto.sim true
```

`salto.sim true` usa un cuerpo simulado en vez de la cámara. La página del navegador tiene lo mismo
con `?sim=1`, y `tools/web-client-check.mjs` prueba la tele desde la terminal.
