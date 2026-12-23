package dev.faustin0.bus.bot.ingest.edge

import cats.effect.{ IO, Ref }
import cats.effect.std.Env
import cats.effect.unsafe.implicits.global
import dev.faustin0.bus.bot.ingest.{ IngestLogger, LambdaEventCodec, WebhookHandler }

import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

object LambdaEntrypoint:

  private lazy val sqsClient: SQSClient = new SQSClient()

  // Cached once per warm Lambda container
  private val handlerCache: Ref[IO, Option[WebhookHandler[IO]]] = Ref.unsafe(None)

  private def loadHandler: IO[WebhookHandler[IO]] =
    handlerCache.get.flatMap {
      case Some(existing) => IO.pure(existing)
      case None           =>
        for
          queueUrl    <- requireEnv("SQS_QUEUE_URL")
          secretToken <- requireEnv("TELEGRAM_WEBHOOK_SECRET_TOKEN")
          appVersion  <- Env[IO].get("APP_VERSION")
          logger       = IngestLogger.console[IO](appVersion)
          publisher    = SqsPublisherLive.live(sqsClient, queueUrl)
          handler      = new WebhookHandler[IO](secretToken, publisher, logger)
          _           <- handlerCache.set(Some(handler))
        yield handler
    }

  private def requireEnv(name: String): IO[String] =
    Env[IO].get(name).flatMap {
      case Some(value) if value.trim.nonEmpty => IO.pure(value.trim)
      case _                                  => IO.raiseError(new IllegalStateException(s"Missing required environment variable: $name"))
    }

  private def program(event: js.Any): IO[js.Any] =
    for
      handler   <- loadHandler
      eventJson <- IO(js.JSON.stringify(event))
      request   <- IO.fromEither(LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8))
      response  <- handler.handle(request)
    yield js.JSON.parse(LambdaEventCodec.encodeResponse(response))

  @JSExportTopLevel("handler")
  def handler(event: js.Any): js.Promise[js.Any] =
    program(event).unsafeToPromise()
