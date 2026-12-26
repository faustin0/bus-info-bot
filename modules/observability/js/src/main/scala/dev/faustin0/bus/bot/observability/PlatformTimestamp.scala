package dev.faustin0.bus.bot.observability

import scala.scalajs.js

private[observability] object PlatformTimestamp:

  // Scala.js javalib omits java.time.Instant (so Clock[F].realTimeInstant would require adding
  // scala-java-time and bloating the Lambda JS bundle). Format Clock[F].realTime epoch millis
  // directly via V8's built-in Date.toISOString() for RFC 3339 / ISO-8601 timestamps.
  def formatIso(epochMillis: Long): String =
    new js.Date(epochMillis.toDouble).toISOString()
