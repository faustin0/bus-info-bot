package dev.faustin0.bus.bot.ingest

import cats.syntax.all.*
import io.circe.CursorOp
import io.circe.literal.*
import munit.FunSuite

class TelegramUpdateParserSuite extends FunSuite:

  test("returns None or fallback chatId when nested chat id fields are null or have unexpected shapes") {
    assertEquals(
      TelegramUpdateParser.parse(json"""{"update_id":778,"message":{"chat":{"id":""}}}""".noSpaces),
      Right(TelegramMeta(updateId = 778L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse(json"""{"update_id":779,"message":"unexpected"}""".noSpaces),
      Right(TelegramMeta(updateId = 779L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse(
        json"""{"update_id":780,"callback_query":{"message":"unexpected","from":{"id":999}}}""".noSpaces
      ),
      Right(TelegramMeta(updateId = 780L, chatId = Some("999")))
    )
    assertEquals(
      TelegramUpdateParser.parse(json"""{"update_id":781,"message":{"chat":{"id":"chat-str"}}}""".noSpaces),
      Right(TelegramMeta(updateId = 781L, chatId = Some("chat-str")))
    )
    assertEquals(
      TelegramUpdateParser.parse(json"""{"update_id":782,"message":null}""".noSpaces),
      Right(TelegramMeta(updateId = 782L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse(json"""{"update_id":783,"message":{"chat":{"id":null}}}""".noSpaces),
      Right(TelegramMeta(updateId = 783L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse(
        json"""{"update_id":784,"callback_query":{"message":null,"from":{"id":999}}}""".noSpaces
      ),
      Right(TelegramMeta(updateId = 784L, chatId = Some("999")))
    )
  }

  test("preserves ParsingFailure and DecodingFailure context with full Circe paths and causes") {
    TelegramUpdateParser.parse("{not-valid-json") match
      case Left(err @ ParseError.InvalidJson(pf)) =>
        assert(err.getCause eq pf)
        assertEquals(err.getMessage, pf.show)
      case other                                  => fail(s"Expected InvalidJson, got: $other")

    TelegramUpdateParser.parse(json"""{"message":{"chat":{"id":42}}}""".noSpaces) match
      case Left(err @ ParseError.InvalidUpdate(failures)) =>
        assert(err.getCause eq failures.head)
        assertEquals(failures.map(df => CursorOp.opsToPath(df.history)).toList, List(".update_id"))
      case other                                          => fail(s"Expected InvalidUpdate, got: $other")

    TelegramUpdateParser.parse(json"""{"update_id":"not-a-long","message":"unexpected"}""".noSpaces) match
      case Left(ParseError.InvalidUpdate(failures)) =>
        assertEquals(failures.map(df => CursorOp.opsToPath(df.history)).toList, List(".update_id"))
      case other                                    => fail(s"Expected InvalidUpdate, got: $other")

    List("[]", "null", json""""root-string"""".noSpaces).foreach { rawRoot =>
      TelegramUpdateParser.parse(rawRoot) match
        case Left(ParseError.InvalidUpdate(failures)) =>
          assertEquals(failures.map(df => CursorOp.opsToPath(df.history)).toList, List(""))
        case other                                    => fail(s"Expected InvalidUpdate for $rawRoot, got: $other")
    }
  }
