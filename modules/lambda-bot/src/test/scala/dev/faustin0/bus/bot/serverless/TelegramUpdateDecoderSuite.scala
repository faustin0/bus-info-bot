package dev.faustin0.bus.bot.serverless

import io.circe.literal.*
import munit.FunSuite

class TelegramUpdateDecoderSuite extends FunSuite:

  test("decodes valid Telegram text message including Unicode and negative group chat IDs") {
    val payload =
      json"""{
        "update_id": 201,
        "message": {
          "message_id": 99,
          "date": 1735051015,
          "chat": { "id": -1001234567890, "type": "supergroup" },
          "text": "Stazione Centrale 🚌 città"
        }
      }""".noSpaces

    val expectedText = MessageText.from("Stazione Centrale 🚌 città").getOrElse(fail("Expected valid MessageText"))
    assertEquals(
      TelegramUpdateDecoder.parse(payload),
      Right(
        IncomingUpdate.TextMessage(
          updateId = 201L,
          chatId = ChatId(-1001234567890L),
          messageId = MessageId(99L),
          dateEpochSeconds = 1735051015L,
          text = expectedText
        )
      )
    )
  }

  test("classifies non-text messages and other valid Telegram updates as Unsupported") {
    val cases = List(
      json"""{"update_id":301,"message":{"message_id":1,"date":1735051015,"chat":{"id":42},"sticker":{"file_id":"abc"}}}""",
      json"""{"update_id":302,"message":{"message_id":2,"date":1735051015,"chat":{"id":42},"text":"   "}}""",
      json"""{"update_id":303,"callback_query":{"id":"cb1","from":{"id":42},"data":"refresh"}}""",
      json"""{"update_id":304,"edited_message":{"message_id":3,"date":1735051015,"chat":{"id":42},"text":"edit"}}""",
      json"""{"update_id":305,"my_chat_member":{"chat":{"id":42},"new_chat_member":{"status":"kicked"}}}"""
    )

    cases.zipWithIndex.foreach { case (payload, idx) =>
      assertEquals(
        TelegramUpdateDecoder.parse(payload.noSpaces),
        Right(IncomingUpdate.Unsupported(301L + idx))
      )
    }
  }

  test("returns snippet-free UpdateParseError on malformed JSON or invalid update") {
    assertEquals(TelegramUpdateDecoder.parse("{not-valid-json"), Left(UpdateParseError.InvalidJson))
    assertEquals(
      TelegramUpdateDecoder.parse(json"""{"message":{"chat":{"id":42},"text":"303"}}""".noSpaces),
      Left(UpdateParseError.InvalidUpdate)
    )
    assertEquals(
      TelegramUpdateDecoder.parse(json"""{"update_id":"not-a-number"}""".noSpaces),
      Left(UpdateParseError.InvalidUpdate)
    )
  }

  test(
    "MessageText rejects blank strings, caps appendFooter at Telegram 4096-char limit, and blocks raw String misuse"
  ) {
    assertEquals(MessageText.from(""), None)
    assertEquals(MessageText.from("   \n\t "), None)
    val base   = MessageText.from("303 28").getOrElse(fail("Expected valid MessageText"))
    assertEquals(base.appendFooter("⏱ e2e: 42 ms").value, "303 28\n\n⏱ e2e: 42 ms")
    assertEquals(base.appendFooter("   ").value, "303 28")
    val maxMsg = MessageText.from("a" * MessageText.MaxTelegramLength).getOrElse(fail("Expected valid MessageText"))
    val capped = maxMsg.appendFooter("⏱ e2e: 42 ms")
    assertEquals(capped.value.length, MessageText.MaxTelegramLength)
    assert(capped.value.endsWith("…\n\n⏱ e2e: 42 ms"))
    assert(compileErrors("""SendMessageRequest(ChatId(1L), "raw-string")""").nonEmpty)
  }
