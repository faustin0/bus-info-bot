package dev.faustin0.bus.bot.ingest

import java.util.UUID

import scala.concurrent.duration.*

import cats.Applicative
import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import dev.faustin0.bus.bot.ingest.edge.{ Base64Decoder, NodeBuffer }
import dev.faustin0.bus.bot.observability.{
  CloudWatchLoggerFactory,
  LogLevel,
  LogSink,
  MetricsEmitter,
  ServiceInfo,
  TraceContext
}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class LambdaEventCodecSuite extends CatsEffectSuite:

  private val validSecret = "secret-token-edge"
  private val childUuid   = UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789")

  private given Clock[IO] = new Clock[IO]:
    override def applicative: Applicative[IO]  = Applicative[IO]
    override def monotonic: IO[FiniteDuration] = IO.pure(Duration.Zero)
    override def realTime: IO[FiniteDuration]  = IO.pure(1000.millis)

  private given UUIDGen[IO] = new UUIDGen[IO]:
    override def randomUUID: IO[UUID] = IO.pure(childUuid)

  test("decodes Lambda URL event with Circe and base64-encoded UTF-8 body when isBase64Encoded is true") {
    val originalJson = """{"update_id":901,"message":{"chat":{"id":555},"text":"Stazione Centrale 🚌 città"}}"""
    val encodedBody  = NodeBuffer.from(originalJson, "utf8").toString("base64")
    val traceCtx     = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01")

    val eventJson = Json
      .obj(
        "headers"         -> Json.obj("X-Telegram-Bot-Api-Secret-Token" -> validSecret.asJson),
        "body"            -> encodedBody.asJson,
        "isBase64Encoded" -> true.asJson
      )
      .noSpaces

    for
      request                <- IO.fromEither(LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8))
      queue                  <- Ref.of[IO, List[SqsMessage]](Nil)
      pub                     = new SqsPublisher[IO]:
                                  override def publish(msg: SqsMessage): IO[Unit] = queue.update(_ :+ msg)
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo("lambda-ingest"),
                                  sink = LogSink.noop[IO],
                                  minLevel = LogLevel.Info
                                )
      handler                 = new WebhookHandler[IO](validSecret, pub, MetricsEmitter.noop[IO])
      resp                   <- handler.handle(request, traceCtx)
      msgs                   <- queue.get
    yield
      assertEquals(request.rawBody, originalJson)
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(
        msgs,
        List(
          SqsMessage(
            body = originalJson,
            groupId = "555",
            deduplicationId = "901",
            traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-abcdef0123456789-01"
          )
        )
      )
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
