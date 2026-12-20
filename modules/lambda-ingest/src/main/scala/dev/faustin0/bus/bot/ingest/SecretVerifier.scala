package dev.faustin0.bus.bot.ingest

import java.nio.charset.StandardCharsets

object SecretVerifier:

  private val HeaderName = "x-telegram-bot-api-secret-token"

  def verify(headers: Map[String, String], expectedSecret: String): Boolean =
    if expectedSecret.isEmpty then false
    else
      headers.collectFirst { case (k, v) if k.equalsIgnoreCase(HeaderName) => v }
        .exists(provided =>
          constantTimeEquals(
            provided.getBytes(StandardCharsets.UTF_8),
            expectedSecret.getBytes(StandardCharsets.UTF_8)
          )
        )

  private def constantTimeEquals(a: Array[Byte], b: Array[Byte]): Boolean =
    var diff   = a.length ^ b.length
    val maxLen = math.max(a.length, b.length)
    var i      = 0
    while i < maxLen do
      val left  = if i < a.length then a(i) else 0
      val right = if i < b.length then b(i) else 0
      diff |= (left ^ right)
      i += 1
    diff == 0
