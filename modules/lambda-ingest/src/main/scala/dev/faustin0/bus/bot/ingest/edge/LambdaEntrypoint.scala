package dev.faustin0.bus.bot.ingest.edge

import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

import cats.effect.{ IO, Ref }
import cats.effect.std.Env
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import dev.faustin0.bus.bot.ingest.{ LambdaEventCodec, SqsPublisher, WebhookHandler }
import dev.faustin0.bus.bot.observability.{
  CloudWatchEmfEmitter,
  CloudWatchLoggerFactory,
  LogLevel,
  LogSink,
  MetricsEmitter,
  PlatformLogSink,
  ServiceInfo,
  TraceContext
}
import org.typelevel.log4cats.LoggerFactory

object LambdaEntrypoint:

  final private case class RuntimeConfig(
    secretToken: String,
    publisher: SqsPublisher[IO],
    serviceInfo: ServiceInfo,
    minLevel: LogLevel
  )

  private lazy val sqsClient: SQSClient                   = new SQSClient()
  private val logSink: LogSink[IO]                        = PlatformLogSink.stdout[IO]
  private val metricsEmitter: MetricsEmitter[IO]          = CloudWatchEmfEmitter.make[IO](logSink)
  private val configCache: Ref[IO, Option[RuntimeConfig]] = Ref.unsafe(None)

  private def loadConfig: IO[RuntimeConfig] =
    configCache.get.flatMap {
      case Some(existing) => IO.pure(existing)
      case None           =>
        (
          requireEnv("SQS_QUEUE_URL"),
          requireEnv("TELEGRAM_WEBHOOK_SECRET_TOKEN"),
          Env[IO].get("AWS_LAMBDA_LOG_LEVEL"),
          Env[IO].get("APP_VERSION")
        ).mapN { (queueUrl, secretToken, rawLogLevel, rawVersion) =>
          RuntimeConfig(
            secretToken = secretToken,
            publisher = SqsPublisherLive.live(sqsClient, queueUrl),
            serviceInfo = ServiceInfo(WebhookHandler.ServiceName, rawVersion.map(_.trim).filter(_.nonEmpty)),
            minLevel = LogLevel.fromEnv(rawLogLevel, default = LogLevel.Info)
          )
        }.flatTap(cfg => configCache.set(Some(cfg)))
    }

  private def requireEnv(name: String): IO[String] =
    Env[IO]
      .get(name)
      .map(_.map(_.trim).filter(_.nonEmpty))
      .flatMap(IO.fromOption(_)(new IllegalStateException(s"Missing required environment variable: $name")))

  private def extractRequestId(context: js.Dynamic): Option[String] =
    Option(context)
      .filterNot(js.isUndefined)
      .flatMap(c => Option(c.awsRequestId))
      .filterNot(js.isUndefined)
      .map(_.asInstanceOf[Any])
      .collect { case s: String if s.trim.nonEmpty => s.trim }

  private def extractTraceparent(headers: Map[String, String]): Option[String] =
    headers.collectFirst { case (k, v) if k.equalsIgnoreCase("traceparent") => v }

  private def program(event: js.Dynamic, context: js.Dynamic): IO[js.Object] =
    for
      cfg       <- loadConfig
      eventJson <- IO(js.JSON.stringify(event))
      request   <- IO.fromEither(LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8))
      traceCtx  <- TraceContext.fromHeaderOrNew[IO](extractTraceparent(request.headers))
      baseCtx    = Map("trace_id" -> traceCtx.traceId, "span_id" -> traceCtx.spanId) ++
                     extractRequestId(context).map("invocation_id" -> _)
      response  <- {
        given LoggerFactory[IO] =
          CloudWatchLoggerFactory.make[IO](cfg.serviceInfo, logSink, cfg.minLevel, baseCtx)
        new WebhookHandler[IO](cfg.secretToken, cfg.publisher, metricsEmitter).handle(request, traceCtx)
      }
    yield js.JSON.parse(LambdaEventCodec.encodeResponse(response)).asInstanceOf[js.Object]

  @JSExportTopLevel("handler")
  def handler(event: js.Dynamic, context: js.Dynamic): js.Promise[js.Object] =
    program(event, context).unsafeToPromise()
