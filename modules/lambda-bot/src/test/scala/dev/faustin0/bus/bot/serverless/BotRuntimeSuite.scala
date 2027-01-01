package dev.faustin0.bus.bot.serverless

import scala.concurrent.duration.*

import cats.effect.{ IO, Ref, Resource }
import cats.effect.std.Env
import dev.faustin0.bus.bot.observability.{ LogSink, ObservabilityTestFixtures }
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.http4s.{ HttpApp, Response, Status }
import org.http4s.circe.jsonEncoder
import org.http4s.client.Client
import org.typelevel.ci.*

class BotRuntimeSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val rawToken = "987654321:AABotRuntimeSecretToken"

  private def mapEnv(values: Map[String, String]): Env[IO] = new Env[IO]:
    override def get(name: String): IO[Option[String]]                              = IO.pure(values.get(name))
    override def entries: IO[scala.collection.immutable.Iterable[(String, String)]] = IO.pure(values)

  test("fails resource acquisition when TELEGRAM_BOT_TOKEN is missing or blank") {
    given Env[IO] = mapEnv(Map("TELEGRAM_BOT_TOKEN" -> "   "))
    val noopHttp  = Resource.pure[IO, Client[IO]](Client.fromHttpApp(HttpApp.notFound[IO]))

    BotRuntime
      .resource[IO](noopHttp, LogSink.noop[IO])
      .use(_ => IO.unit)
      .attempt
      .map {
        case Left(err: IllegalStateException) => assert(err.getMessage.contains("TELEGRAM_BOT_TOKEN"))
        case other                            => fail(s"Expected IllegalStateException, got: $other")
      }
  }

  test("wires pure Resource handler, echoes message with traceparent, attaches invocation_id, and never leaks token") {
    val traceId     = "4bf92f3577b34da6a3ce929d0e0e4736"
    val traceparent = s"00-$traceId-00f067aa0ba902b7-01"
    val body        =
      json"""{
        "update_id": 701,
        "message": {
          "message_id": 5,
          "date": 1735051015,
          "chat": { "id": 77 },
          "text": "303"
        }
      }""".noSpaces

    given Env[IO] = mapEnv(
      Map(
        "TELEGRAM_BOT_TOKEN"   -> rawToken,
        "AWS_LAMBDA_LOG_LEVEL" -> "INFO",
        "APP_VERSION"          -> "v1.0.0"
      )
    )

    for
      capturedHeader <- Ref.of[IO, Option[String]](None)
      capturedBody   <- Ref.of[IO, Option[String]](None)
      sinkLines      <- Ref.of[IO, Vector[String]](Vector.empty)
      client          = Client.fromHttpApp[IO](HttpApp { req =>
                          req.bodyText.compile.string.flatMap { reqBody =>
                            capturedHeader.set(req.headers.get(ci"traceparent").map(_.head.value)) *>
                              capturedBody.set(Some(reqBody)) *>
                              IO.pure(Response[IO](Status.Ok).withEntity(json"""{"ok":true,"result":{"message_id":9}}"""))
                          }
                        })
      resp           <- BotRuntime
                          .resource[IO](Resource.pure(client), recordingSink(sinkLines))
                          .use { invoke =>
                            invoke(
                              SqsEvent(
                                List(
                                  SqsRecord(
                                    messageId = "sqs-rt-1",
                                    body = body,
                                    messageGroupId = Some("77"),
                                    traceparent = Some(traceparent)
                                  )
                                )
                              ),
                              Some("aws-req-123")
                            )
                          }
      tp             <- capturedHeader.get
      sentBody       <- capturedBody.get
      lines          <- sinkLines.get
    yield
      assertEquals(resp, SqsBatchResponse.Empty)
      assert(tp.exists(_.startsWith(s"00-$traceId-")))
      assert(sentBody.exists(b => b.contains("303") && b.contains("e2e:")))
      assert(lines.forall(!_.contains(rawToken)), "Bot token must never appear in stdout logs or EMF metrics")
      val appLogJsons = lines.flatMap(parse(_).toOption).filterNot(_.hcursor.downField("_aws").succeeded)
      assert(appLogJsons.nonEmpty)
      assert(
        appLogJsons.forall(_.hcursor.downField("faas").get[String]("invocation_id") == Right("aws-req-123")),
        "All application logs must include faas.invocation_id from the Lambda invocation context"
      )
  }

  test("recordUnhandledFailure emits invocation-correlated error log and error metrics with APP_VERSION") {
    given Env[IO] = mapEnv(Map("APP_VERSION" -> "v1.2.3", "TELEGRAM_BOT_TOKEN" -> rawToken))

    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      _     <- BotRuntime.recordUnhandledFailure[IO](
                 logSink = recordingSink(lines),
                 invocationId = Some("aws-req-err"),
                 elapsed = 12.millis,
                 err = new IllegalStateException("Malformed SQS event")
               )
      out   <- lines.get
    yield
      assertEquals(out.size, 3)
      assert(out.forall(!_.contains(rawToken)))
      assert(out.exists(_.contains("aws-req-err")))
      assert(out.exists(_.contains("v1.2.3")))
      assert(out.exists(_.contains("BotUpdates")))
      assert(out.exists(_.contains("BotLatencyMs")))
  }
