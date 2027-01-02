package dev.faustin0.bus.bot.ingest

import scala.concurrent.duration.FiniteDuration

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.effect.Clock
import cats.effect.std.UUIDGen
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.{ EmfMetric, MetricDatum, MetricsEmitter, TraceContext }
import org.typelevel.log4cats.{ LoggerFactory, SelfAwareStructuredLogger }

final class WebhookHandler[F[_]: {MonadThrow, Clock, UUIDGen, LoggerFactory}](
  expectedSecret: WebhookSecret,
  publisher: SqsPublisher[F],
  metrics: MetricsEmitter[F]
):
  import WebhookHandler.*

  private val logger: SelfAwareStructuredLogger[F] = LoggerFactory[F].getLogger

  def handle(request: WebhookRequest, traceCtx: TraceContext): F[HttpResponse] =
    for
      (elapsed, result) <- Clock[F].timed(process(request, traceCtx))
      _                 <- observe(result, traceCtx, elapsed)
    yield result.response

  private def process(request: WebhookRequest, traceCtx: TraceContext): F[HandleResult] =
    (for
      _    <- SecretVerifier.verify(request.headers, expectedSecret).leftMap(HandleResult.Unauthorized(_))
      meta <- TelegramUpdateParser.parse(request.rawBody).leftMap(HandleResult.Ignored(_))
    yield meta).fold(_.pure[F], publishUpdate(request.rawBody, traceCtx, _))

  private def publishUpdate(
    rawBody: String,
    traceCtx: TraceContext,
    meta: TelegramMeta
  ): F[HandleResult] =
    for
      childSpan  <- traceCtx.childSpan[F]
      message     = SqsMessage(
                      body = rawBody,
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
    val traceProps = traceCtx.correlationContext
    val reqLogger  = logger.addContext(traceProps)
    result match
      case HandleResult.Unauthorized(err) =>
        reqLogger.warn(Map("reason" -> secretErrorReason(err)))("Unauthorized webhook request") *>
          metrics.emit(outcomeMetric(result.outcome, elapsed, traceProps))

      case HandleResult.Ignored(err) =>
        reqLogger.warn(Map("reason" -> parseErrorReason(err)), err)(
          "Malformed or non-update Telegram payload ignored"
        ) *>
          metrics.emit(outcomeMetric(result.outcome, elapsed, traceProps))

      case HandleResult.Accepted(meta) =>
        val ctx = metaContext(meta)
        reqLogger.info(ctx)("Update forwarded to SQS") *>
          metrics.emit(outcomeMetric(result.outcome, elapsed, traceProps ++ ctx))

      case HandleResult.PublishFailed(meta, err) =>
        val ctx = metaContext(meta)
        reqLogger.error(ctx, err)("Failed to publish update to SQS") *>
          metrics.emit(outcomeMetric(result.outcome, elapsed, traceProps ++ ctx))

object WebhookHandler:

  private val DimensionSets: NonEmptyList[List[String]] =
    NonEmptyList.of(List("Service", "Outcome"), List("Service"))

  private def outcomeMetric(
    outcome: WebhookOutcome,
    elapsed: FiniteDuration,
    properties: Map[String, String]
  ): EmfMetric =
    EmfMetric(
      namespace = Configs.MetricsNamespace,
      dimensionSets = DimensionSets,
      dimensions = Map("Service" -> Configs.ServiceName, "Outcome" -> outcome.value),
      metrics = NonEmptyList.of(
        MetricDatum.count("WebhookRequests"),
        MetricDatum.milliseconds("WebhookLatencyMs", elapsed)
      ),
      properties = properties
    )

  private enum HandleResult(val outcome: WebhookOutcome, val response: HttpResponse):

    case Unauthorized(err: SecretVerificationError)
        extends HandleResult(WebhookOutcome.Unauthorized, HttpResponse(403, "Forbidden"))

    case Ignored(err: ParseError) extends HandleResult(WebhookOutcome.Ignored, HttpResponse(200, "Ignored"))

    case Accepted(meta: TelegramMeta) extends HandleResult(WebhookOutcome.Accepted, HttpResponse(200, "OK"))

    case PublishFailed(meta: TelegramMeta, cause: Throwable)
        extends HandleResult(WebhookOutcome.Error, HttpResponse(500, "Internal Error"))

  private def metaContext(meta: TelegramMeta): Map[String, String] =
    Map("update_id" -> meta.updateId.toString) ++ meta.chatId.map("chat_id" -> _)

  private def secretErrorReason(err: SecretVerificationError): String = err match
    case SecretVerificationError.MissingHeader       => "missing_header"
    case SecretVerificationError.TokenMismatch(_, _) => "token_mismatch"

  private def parseErrorReason(err: ParseError): String = err match
    case _: ParseError.InvalidJson   => "invalid_json"
    case _: ParseError.InvalidUpdate => "invalid_update"
