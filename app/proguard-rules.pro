# Java-WebSocket logs through slf4j; without a binding on Android it falls back to a no-op logger.
-dontwarn org.slf4j.**
-keep class org.java_websocket.** { *; }
