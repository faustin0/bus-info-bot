package dev.faustin0.bus.bot.ingest.edge

import cats.data.NonEmptyList
import cats.effect.std.Env
import cats.effect.unsafe.implicits.global
import cats.effect.{ Clock, IO, Ref }
import cats.syntax.all.*
import dev.faustin0.bus.bot.ingest.*
import dev.faustin0.bus.bot.observability.*
import org.typelevel.log4cats.LoggerFactory

import scala.concurrent.duration.FiniteDuration
import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

object LambdaEntrypoint:

  final private case class RuntimeComponents(
    secretToken: WebhookSecret,
    publisher: SqsPublisher[IO],
    loggerFactory: LoggerFactory[IO]
  )

  private lazy val sqsClient: SQSClient          = new SQSClient()
  private val logSink: LogSink[IO]               = PlatformLogSink.stdout[IO]
  private val metricsEmitter: MetricsEmitter[IO] = CloudWatchEmfEmitter.make[IO](logSink)

  private val bootstrapLoggerFactory: LoggerFactory[IO] =
    CloudWatchLoggerFactory.make[IO](ServiceInfo(Configs.ServiceName), logSink, LogLevel.Error)

  private val componentsCache: Ref[IO, Option[RuntimeComponents]] = Ref.unsafe(None)

  private def loadComponents: IO[RuntimeComponents] =
    componentsCache.get.flatMap {
      case Some(existing) => IO.pure(existing)
      case None           =>
        (
          requireEnv("SQS_QUEUE_URL"),
          requireSecret("TELEGRAM_WEBHOOK_SECRET_TOKEN"),
          Env[IO].get("AWS_LAMBDA_LOG_LEVEL"),
          Env[IO].get("APP_VERSION")
        ).mapN { (queueUrl, secretToken, rawLogLevel, rawVersion) =>
          val serviceInfo = ServiceInfo(Configs.ServiceName, rawVersion)
          val minLevel    = LogLevel.fromEnv(rawLogLevel, default = LogLevel.Info)
          RuntimeComponents(
            secretToken = secretToken,
            publisher = SqsPublisherLive.live(sqsClient, queueUrl),
            loggerFactory = CloudWatchLoggerFactory.make[IO](serviceInfo, logSink, minLevel)
          )
        }.flatTap(components => componentsCache.set(Some(components)))
    }

  private def requireEnv(name: String): IO[String] =
    Env[IO]
      .get(name)
      .map(_.map(_.trim).filter(_.nonEmpty))
      .flatMap(IO.fromOption(_)(new IllegalStateException(s"Missing required environment variable: $name")))

  private def requireSecret(name: String): IO[WebhookSecret] =
    Env[IO]
      .get(name)
      .map(_.flatMap(WebhookSecret.from))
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

  private def runInvocation(event: js.Dynamic, invocationCtx: Map[String, String]): IO[js.Object] =
    for
      components             <- loadComponents
      given LoggerFactory[IO] = components.loggerFactory.addContext(invocationCtx)
      eventJson              <- IO(js.JSON.stringify(event))
      request                <- IO.fromEither(LambdaEventCodec.decodeRequest(eventJson, Base64Decoder.decodeUtf8))
      traceCtx               <- TraceContext.fromHeaderOrNew[IO](extractTraceparent(request.headers))
      response               <- new WebhookHandler[IO](components.secretToken, components.publisher, metricsEmitter)
                                  .handle(request, traceCtx)
    yield js.JSON.parse(LambdaEventCodec.encodeResponse(response)).asInstanceOf[js.Object]

  private def recordUnhandledFailure(
    invocationCtx: Map[String, String],
    elapsed: FiniteDuration,
    err: Throwable
  ): IO[Unit] =
    val fallbackLogger = bootstrapLoggerFactory.addContext(invocationCtx).getLogger
    fallbackLogger.error(err)("Unhandled Lambda invocation failure") *>
      metricsEmitter
        .emit(
          EmfMetric(
            namespace = Configs.MetricsNamespace,
            dimensionSets = NonEmptyList.of(List("Service", "Outcome"), List("Service")),
            dimensions = Map("Service" -> Configs.ServiceName, "Outcome" -> "error"),
            metrics = NonEmptyList.of(
              MetricDatum.count("WebhookRequests"),
              MetricDatum.milliseconds("WebhookLatencyMs", elapsed)
            )
          )
        )

  private def program(event: js.Dynamic, context: js.Dynamic): IO[js.Object] =
    val invocationCtx =
      extractRequestId(context).fold(Map.empty[String, String])(CorrelationKeys.invocationContext)
    Clock[IO].timed(runInvocation(event, invocationCtx).attempt).flatMap {
      case (_, Right(responseObj)) => IO.pure(responseObj)
      case (elapsed, Left(err))    => recordUnhandledFailure(invocationCtx, elapsed, err) *> IO.raiseError(err)
    }

  @JSExportTopLevel("handler")
  def handler(event: js.Dynamic, context: js.Dynamic): js.Promise[js.Object] =
    program(event, context).unsafeToPromise()
