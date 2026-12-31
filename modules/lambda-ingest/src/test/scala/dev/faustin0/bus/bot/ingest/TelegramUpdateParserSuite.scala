package dev.faustin0.bus.bot.ingest

import munit.FunSuite

class TelegramUpdateParserSuite extends FunSuite:

  test("returns None chatId when nested chat id fields have unexpected shapes") {
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":778,"message":{"chat":{"id":""}}}"""),
      Right(TelegramMeta(updateId = 778L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":779,"message":"unexpected"}"""),
      Right(TelegramMeta(updateId = 779L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":780,"callback_query":{"message":"unexpected","from":{"id":999}}}"""),
      Right(TelegramMeta(updateId = 780L, chatId = Some("999")))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":781,"message":{"chat":{"id":"chat-str"}}}"""),
      Right(TelegramMeta(updateId = 781L, chatId = Some("chat-str")))
    )
  }

  test("returns typed ParseError without embedding raw payload snippets on malformed JSON or missing update_id") {
    assertEquals(
      TelegramUpdateParser.parse("{not-valid-json"),
      Left(ParseError.InvalidJson)
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"message":{"chat":{"id":42}}}"""),
      Left(ParseError.MissingUpdateId)
    )
  }
