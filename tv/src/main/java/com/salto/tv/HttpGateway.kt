package com.salto.tv

import android.util.Log
import fi.iki.elonen.NanoHTTPD

/**
 * The door the QR points at, over plain HTTP.
 *
 * The camera needs HTTPS, but *reaching* the TV does not, and a phone that lands straight on a
 * self-signed HTTPS page just sees a red "your connection is not private" screen and gives up. So
 * the QR opens this page instead: if it loads, the network is proven and the player is told, in
 * plain words, what the warning on the next screen means before it appears.
 *
 * It also doubles as the diagnosis: page opens = network fine, problem is elsewhere. Page does not
 * open = the phone cannot reach the TV at all.
 */
class HttpGateway(
    port: Int,
    private val code: String,
    private val secureUrl: () -> String,
    private val tvName: String,
    private val onVisited: () -> Unit,
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.substringBefore('?')
        if (path == "/ping") {
            return newFixedLengthResponse(Response.Status.OK, "text/plain", "salto ok")
        }
        onVisited()
        Log.i(TAG, "gateway visited from ${session.remoteIpAddress}")
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", page())
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun page(): String = """
<!doctype html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>Salto</title>
<style>
  body { margin:0; min-height:100vh; background:#07060f; color:#fff;
         font-family:system-ui,-apple-system,sans-serif; padding:28px 20px; }
  h1 { color:#7cff4a; font-size:26px; margin:0 0 6px; }
  .tv { color:#22e7ff; font-weight:700; }
  p { line-height:1.5; color:#d6d6e0; font-size:16px; }
  a.btn { display:block; margin:26px 0 18px; padding:20px; border-radius:16px; background:#22e7ff;
          color:#07060f; font-size:22px; font-weight:800; text-align:center; text-decoration:none; }
  .warn { border-left:5px solid #ffe24a; background:#171033; border-radius:10px;
          padding:14px 16px; font-size:15px; }
  .warn b { color:#ffe24a; }
  .code { letter-spacing:.35em; font-size:30px; font-weight:800; color:#ff2e88; }
  .small { color:#8b8ba7; font-size:13px; margin-top:24px; }
</style>
</head>
<body>
  <h1>La tele te escucha ✓</h1>
  <p>Estás en la misma red que <span class="tv">$tvName</span>. Falta un paso y jugás.</p>

  <a class="btn" href="${secureUrl()}">EMPEZAR A JUGAR</a>

  <div class="warn">
    Al tocar el botón el celular va a decir <b>«Tu conexión no es privada»</b>.<br>
    Es esta misma tele: tocá <b>Avanzado</b> y después <b>Continuar</b>.<br><br>
    Pasa porque el navegador solo presta la cámara a páginas con candado, y para una tele de casa
    no existe forma de conseguir uno de verdad. No sale nada a internet.
  </div>

  <p class="small">Si preferís la app: instalala y usá el código <span class="code">$code</span></p>
</body>
</html>
    """.trimIndent()

    private companion object {
        const val TAG = "SaltoGateway"
    }
}
