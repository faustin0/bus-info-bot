package dev.faustin0.bus.bot.ingest

import java.util.concurrent.TimeUnit

import scala.concurrent.duration.FiniteDuration

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.effect.Clock
import cats.effect.std.UUIDGen
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.{ EmfMetric, EmfUnit, MetricDatum, MetricsEmitter, TraceContext }
import org.typelevel.log4cats.{ LoggerFactory, SelfAwareStructuredLogger }

final class WebhookHandler[F[_]: MonadThrow: Clock: UUIDGen: LoggerFactory](
  expectedSecret: String,
  publisher: SqsPublisher[F],
  metrics: MetricsEmitter[F]
):
  import WebhookHandler.*

  private val logger: SelfAwareStructuredLogger[F] = LoggerFactory[F].getLogger

  def handle(request: WebhookRequest, traceCtx: TraceContext): F[HttpResponse] =
    for
      timed            <- Clock[F].timed(process(request, traceCtx))
      (elapsed, result) = timed
      _                <- observe(result, traceCtx, elapsed)
    yield result.response

  private def process(request: WebhookRequest, traceCtx: TraceContext): F[HandleResult] =
    SecretVerifier.verify(request.headers, expectedSecret) match
      case Left(err) => HandleResult.Unauthorized(err).pure[F]
      case Right(_)  =>
        TelegramUpdateParser.parse(request.rawBody) match
          case Left(err)   => HandleResult.Ignored(err).pure[F]
          case Right(meta) =>
            for
              childSpan  <- traceCtx.childSpan[F]
              message     = SqsMessage(
                              body = request.rawBody,
                              groupId = meta.chatId.getOrElse(s"update-${meta.updateId}"),
                              deduplicationId = meta.updateId.toString,
                              traceparent = childSpan.toTraceparent
                            )
              publishRes <- publisher.publish(message).attempt
            yield publishRes.fold(
              HandleResult.PublishFailed(meta, _),
              _ => HandleResult.Accepted(meta)
            )

  private def observe(result: HandleResult, traceCtx: TraceContext, elapsed: FiniteDuration): F[Unit] =
    val latencyMs = elapsed.toUnit(TimeUnit.MILLISECONDS)
    val baseProps = baseProperties(traceCtx)
    result match
      case HandleResult.Unauthorized(err) =>
        logger.warn(Map("reason" -> secretErrorReason(err)))("Unauthorized webhook request") *>
          emitMetrics(result.outcome, latencyMs, baseProps)

      case HandleResult.Ignored(err) =>
        logger.warn(Map("reason" -> parseErrorReason(err)))("Malformed or non-update Telegram payload ignored") *>
          emitMetrics(result.outcome, latencyMs, baseProps)

      case HandleResult.Accepted(meta) =>
        val ctx = metaContext(meta)
        logger.info(ctx)("Update forwarded to SQS") *>
          emitMetrics(result.outcome, latencyMs, baseProps ++ ctx)

      case HandleResult.PublishFailed(meta, err) =>
        val ctx = metaContext(meta)
        logger.error(ctx, err)("Failed to publish update to SQS") *>
          emitMetrics(result.outcome, latencyMs, baseProps ++ ctx)

  private def emitMetrics(
    outcome: WebhookOutcome,
    latencyMs: Double,
    properties: Map[String, String]
  ): F[Unit] =
    metrics.emit(
      EmfMetric(
        namespace = MetricsNamespace,
        dimensionSets = DimensionSets,
        dimensions = Map("Service" -> ServiceName, "Outcome" -> outcome.value),
        metrics = NonEmptyList.of(
          MetricDatum("WebhookRequests", 1.0, EmfUnit.Count),
          MetricDatum("WebhookLatencyMs", latencyMs, EmfUnit.Milliseconds)
        ),
        properties = properties
      )
    )

object WebhookHandler:

  val MetricsNamespace: String = "BusInfoBot"
  val ServiceName: String      = "lambda-ingest"

  private val DimensionSets: NonEmptyList[List[String]] =
    NonEmptyList.of(List("Service", "Outcome"), List("Service"))

  private enum HandleResult(val outcome: WebhookOutcome, val response: HttpResponse):

    case Unauthorized(err: SecretVerificationError)
        extends HandleResult(WebhookOutcome.Unauthorized, HttpResponse(403, "Forbidden"))

    case Ignored(err: ParseError)     extends HandleResult(WebhookOutcome.Ignored, HttpResponse(200, "Ignored"))
    case Accepted(meta: TelegramMeta) extends HandleResult(WebhookOutcome.Accepted, HttpResponse(200, "OK"))

    case PublishFailed(meta: TelegramMeta, cause: Throwable)
        extends HandleResult(WebhookOutcome.Error, HttpResponse(500, "Internal Error"))

  private def baseProperties(traceCtx: TraceContext): Map[String, String] =
    Map("trace_id" -> traceCtx.traceId, "span_id" -> traceCtx.spanId)

  private def metaContext(meta: TelegramMeta): Map[String, String] =
    Map("update_id" -> meta.updateId.toString) ++ meta.chatId.map("chat_id" -> _)

  private def secretErrorReason(err: SecretVerificationError): String = err match
    case SecretVerificationError.EmptyExpectedSecret => "empty_expected_secret"
    case SecretVerificationError.MissingHeader       => "missing_header"
    case SecretVerificationError.TokenMismatch(_, _) => "token_mismatch"

  private def parseErrorReason(err: ParseError): String = err match
    case ParseError.InvalidJson(msg) => s"invalid_json: $msg"
    case ParseError.MissingUpdateId  => "missing_update_id"
