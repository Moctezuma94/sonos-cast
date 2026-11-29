# Sonos Cast

Manda **todo el audio de tu Android** (YouTube Music, Spotify, cualquier app) a tus bocinas **Sonos** por Wi-Fi, como si fuera AirPlay. Lo controlas desde tu celular, sin abrir la app de Sonos.

## Descargar

👉 **[Descargar SonosCast.apk](../../releases/latest/download/SonosCast.apk)**

En el celular, abre el enlace y permite "instalar apps de fuentes desconocidas" cuando Android lo pida.

## Uso

1. Abre la app, toca **Buscar bocinas** y marca una o varias. Si marcas varias, se agrupan.
2. Toca **Transmitir** y acepta el aviso de captura de Android. Luego dale play en tu app de música.
3. Los botones de volumen del celular controlan las Sonos.

**Atajo de un toque:** agrega el botón **Sonos Cast** al panel rápido de notificaciones. También puedes dejar presionado el ícono de la app y elegir **Transmitir**.

## Requisitos y limitaciones

- Android 10 o superior, en el mismo Wi-Fi que las bocinas.
- Hay unos 2–3 segundos de retraso por el buffer de Sonos. Para música no importa, pero no sirve para sincronizar video.
- Algunas apps con protección (por ejemplo Netflix) bloquean la captura de audio.
- Android pide confirmar la captura cada vez que inicias. Es una regla del sistema y ninguna app puede saltársela.
- Probado con Sonos One (Gen 2), Roam y Ray.

## Cómo funciona

1. Captura el audio del sistema con `AudioPlaybackCapture`.
2. Sirve ese audio como stream WAV desde el celular en `http://<ip>:8090/stream.wav`.
3. Le indica a las Sonos que reproduzcan el stream mediante UPnP (AVTransport y RenderingControl, puerto 1400).

## Compilar

JDK 17, Android SDK 34 y Gradle 8.7:

```
gradle assembleDebug
```
