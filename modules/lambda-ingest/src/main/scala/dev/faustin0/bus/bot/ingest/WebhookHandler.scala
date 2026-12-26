package dev.faustin0.bus.bot.ingest

import java.util.concurrent.TimeUnit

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

  private val logger: SelfAwareStructuredLogger[F] = LoggerFactory[F].getLogger

  def handle(request: WebhookRequest, traceCtx: TraceContext): F[HttpResponse] =
    SecretVerifier.verify(request.headers, expectedSecret) match
      case Left(err) =>
        val reason = WebhookHandler.secretErrorReason(err)
        logger.warn(Map("reason" -> reason))("Unauthorized webhook request") *>
          emitMetric(WebhookOutcome.Unauthorized, None, WebhookHandler.baseProperties(traceCtx)) *>
          HttpResponse(403, "Forbidden").pure[F]

      case Right(_) =>
        TelegramUpdateParser.parse(request.rawBody) match
          case Left(err) =>
            val reason = WebhookHandler.parseErrorReason(err)
            logger.warn(Map("reason" -> reason))("Malformed or non-update Telegram payload ignored") *>
              emitMetric(WebhookOutcome.Ignored, None, WebhookHandler.baseProperties(traceCtx)) *>
              HttpResponse(200, "Ignored").pure[F]

          case Right(meta) =>
            for
              childSpan  <- traceCtx.childSpan[F]
              message     = SqsMessage(
                              body = request.rawBody,
                              groupId = meta.chatId.getOrElse(s"update-${meta.updateId}"),
                              deduplicationId = meta.updateId.toString,
                              traceparent = childSpan.toTraceparent
                            )
              start      <- Clock[F].monotonic
              publishRes <- publisher.publish(message).attempt
              end        <- Clock[F].monotonic
              latencyMs   = (end - start).toUnit(TimeUnit.MILLISECONDS)
              logCtx      = Map("update_id" -> meta.updateId.toString) ++ meta.chatId.map("chat_id" -> _)
              props       = WebhookHandler.baseProperties(traceCtx) ++ logCtx
              response   <- publishRes match
                              case Right(_)  =>
                                logger.info(logCtx)("Update forwarded to SQS") *>
                                  emitMetric(WebhookOutcome.Accepted, Some(latencyMs), props) *>
                                  HttpResponse(200, "OK").pure[F]
                              case Left(err) =>
                                logger.error(logCtx, err)("Failed to publish update to SQS") *>
                                  emitMetric(WebhookOutcome.Error, Some(latencyMs), props) *>
                                  HttpResponse(500, "Internal Error").pure[F]
            yield response

  private def emitMetric(
    outcome: WebhookOutcome,
    sqsLatencyMs: Option[Double],
    properties: Map[String, String]
  ): F[Unit] =
    val requestMetric = MetricDatum("WebhookRequests", 1.0, EmfUnit.Count)
    val latencyMetric = sqsLatencyMs.map(ms => MetricDatum("SqsPublishLatencyMs", ms, EmfUnit.Milliseconds))
    val allMetrics    = NonEmptyList(requestMetric, latencyMetric.toList)
    metrics.emit(
      EmfMetric(
        namespace = WebhookHandler.MetricsNamespace,
        dimensionSets = WebhookHandler.DimensionSets,
        dimensions = Map(
          "Service" -> WebhookHandler.ServiceName,
          "Outcome" -> outcome.value
        ),
        metrics = allMetrics,
        properties = properties
      )
    )

object WebhookHandler:

  val MetricsNamespace: String = "BusInfoBot"
  val ServiceName: String      = "lambda-ingest"

  private val DimensionSets: NonEmptyList[List[String]] =
    NonEmptyList.of(List("Service", "Outcome"), List("Service"))

  private def baseProperties(traceCtx: TraceContext): Map[String, String] =
    Map(
      "trace_id" -> traceCtx.traceId,
      "span_id"  -> traceCtx.spanId
    )

  private def secretErrorReason(err: SecretVerificationError): String = err match
    case SecretVerificationError.EmptyExpectedSecret => "empty_expected_secret"
    case SecretVerificationError.MissingHeader       => "missing_header"
    case SecretVerificationError.TokenMismatch(_, _) => "token_mismatch"

  private def parseErrorReason(err: ParseError): String = err match
    case ParseError.InvalidJson(msg) => s"invalid_json: $msg"
    case ParseError.MissingUpdateId  => "missing_update_id"
