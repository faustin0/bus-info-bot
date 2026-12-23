package dev.faustin0.bus.bot.ingest

import java.nio.charset.StandardCharsets

object SecretVerifier:

  private val HeaderName = "x-telegram-bot-api-secret-token"

  def verify(headers: Map[String, String], expectedSecret: String): Either[SecretVerificationError, Unit] =
    for
      _            <- Either.cond(expectedSecret.nonEmpty, (), SecretVerificationError.EmptyExpectedSecret)
      provided     <- headers.collectFirst { case (k, v) if k.equalsIgnoreCase(HeaderName) => v }
                        .toRight(SecretVerificationError.MissingHeader)
      providedBytes = provided.getBytes(StandardCharsets.UTF_8)
      expectedBytes = expectedSecret.getBytes(StandardCharsets.UTF_8)
      _            <- Either.cond(
                        constantTimeEquals(providedBytes, expectedBytes),
                        (),
                        SecretVerificationError.TokenMismatch(
                          providedLength = providedBytes.length,
                          expectedLength = expectedBytes.length
                        )
                      )
    yield ()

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
