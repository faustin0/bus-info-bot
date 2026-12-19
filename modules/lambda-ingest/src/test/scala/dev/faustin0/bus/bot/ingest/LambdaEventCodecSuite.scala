package dev.faustin0.bus.bot.ingest

import cats.effect.{ IO, Ref }
import dev.faustin0.bus.bot.ingest.edge.{ Base64Decoder, NodeBuffer }
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite

class LambdaEventCodecSuite extends CatsEffectSuite:

  private val validSecret = "secret-token-edge"

  test("decodes Lambda URL event with Circe and base64-encoded UTF-8 body when isBase64Encoded is true") {
    val originalJson = """{"update_id":901,"message":{"chat":{"id":555},"text":"Stazione Centrale 🚌 città"}}"""
    val encodedBody  = NodeBuffer.from(originalJson, "utf8").toString("base64")

    val eventJson = Json
      .obj(
        "headers"         -> Json.obj("X-Telegram-Bot-Api-Secret-Token" -> validSecret.asJson),
        "body"            -> encodedBody.asJson,
        "isBase64Encoded" -> true.asJson
      )
      .noSpaces

    for
      request <- IO.fromEither(LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8))
      queue   <- Ref.of[IO, List[SqsMessage]](Nil)
      pub      = new SqsPublisher[IO]:
                   override def publish(msg: SqsMessage): IO[Unit] = queue.update(_ :+ msg)
      handler  = new WebhookHandler[IO](validSecret, pub, IngestLogger.noop[IO])
      resp    <- handler.handle(request)
      msgs    <- queue.get
    yield
      assertEquals(request.rawBody, originalJson)
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(msgs, List(SqsMessage(body = originalJson, groupId = "555", deduplicationId = "901")))
  }

  test("preserves raw body when isBase64Encoded is false") {
    val rawJson   = """{"update_id":902,"message":{"chat":{"id":12},"text":"303"}}"""
    val eventJson = Json
      .obj(
        "headers"         -> Json.obj("x-telegram-bot-api-secret-token" -> validSecret.asJson),
        "body"            -> rawJson.asJson,
        "isBase64Encoded" -> false.asJson
      )
      .noSpaces

    val result = LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8)
    assertEquals(
      result,
      Right(WebhookRequest(headers = Map("x-telegram-bot-api-secret-token" -> validSecret), rawBody = rawJson))
    )
  }

  test("handles missing headers, body, and isBase64Encoded gracefully") {
    val result = LambdaEventCodec.decodeRequest("{}", Base64Decoder.decodeUtf8)
    assertEquals(result, Right(WebhookRequest(headers = Map.empty, rawBody = "")))
  }

  test("handles null headers, body, and isBase64Encoded gracefully") {
    val result = LambdaEventCodec.decodeRequest(
      """{"headers":null,"body":null,"isBase64Encoded":null}""",
      Base64Decoder.decodeUtf8
    )
    assertEquals(result, Right(WebhookRequest(headers = Map.empty, rawBody = "")))
  }

  test("encodes HttpResponse as Lambda Function URL JSON response via Circe") {
    val encoded  = LambdaEventCodec.encodeResponse(HttpResponse(200, "OK"))
    val parsed   = parse(encoded)
    val expected = Json.obj(
      "statusCode" -> 200.asJson,
      "headers"    -> Json.obj("content-type" -> "text/plain; charset=utf-8".asJson),
      "body"       -> "OK".asJson
    )
    assertEquals(parsed, Right(expected))
  }
