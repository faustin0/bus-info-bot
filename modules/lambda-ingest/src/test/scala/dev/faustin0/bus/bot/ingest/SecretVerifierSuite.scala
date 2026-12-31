package dev.faustin0.bus.bot.ingest

import munit.FunSuite

class SecretVerifierSuite extends FunSuite:

  private val validRaw    = "super-secret-telegram-token-123"
  private val validSecret = WebhookSecret.from(validRaw).getOrElse(fail("Expected valid WebhookSecret"))

  test("WebhookSecret.from rejects empty and whitespace-only values and prevents raw String misuse") {
    assertEquals(WebhookSecret.from(""), None)
    assertEquals(WebhookSecret.from("   "), None)
    assertEquals(WebhookSecret.from(s"  $validRaw  ").map(_.value), Some(validRaw))
    assert(compileErrors("""SecretVerifier.verify(Map.empty, "raw-string")""").nonEmpty)
  }

  test("SecretVerifier returns typed failures for missing header and token mismatch, and succeeds case-insensitively") {
    assertEquals(
      SecretVerifier.verify(Map.empty, validSecret),
      Left(SecretVerificationError.MissingHeader)
    )
    assertEquals(
      SecretVerifier.verify(Map("x-telegram-bot-api-secret-token" -> "short"), validSecret),
      Left(SecretVerificationError.TokenMismatch(providedLength = 5, expectedLength = validRaw.length))
    )
    assertEquals(
      SecretVerifier.verify(Map("X-Telegram-Bot-Api-Secret-Token" -> validRaw), validSecret),
      Right(())
    )
  }
