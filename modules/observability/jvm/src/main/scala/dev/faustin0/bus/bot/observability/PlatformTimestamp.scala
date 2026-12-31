package dev.faustin0.bus.bot.observability

import java.time.Instant
import java.time.format.{ DateTimeFormatter, DateTimeFormatterBuilder }

private[observability] object PlatformTimestamp:

  // Always emit 3 fractional millisecond digits (e.g. `.000Z`) so JVM output matches JS `Date.toISOString()`
  // even when epochMillis falls on an exact second boundary.
  private val IsoMillisFormatter: DateTimeFormatter =
    new DateTimeFormatterBuilder().appendInstant(3).toFormatter()

  def formatIso(epochMillis: Long): String =
    IsoMillisFormatter.format(Instant.ofEpochMilli(epochMillis))
