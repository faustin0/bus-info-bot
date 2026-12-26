package dev.faustin0.bus.bot.observability

import java.time.Instant

private[observability] object PlatformTimestamp:

  def formatIso(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).toString
