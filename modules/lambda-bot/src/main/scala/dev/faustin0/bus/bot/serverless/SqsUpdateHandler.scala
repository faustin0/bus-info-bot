package dev.faustin0.bus.bot.serverless

import scala.concurrent.duration.FiniteDuration

import cats.MonadThrow
import cats.effect.Clock
import cats.effect.std.UUIDGen
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.{ MetricsEmitter, TraceContext }
import org.typelevel.log4cats.{ LoggerFactory, SelfAwareStructuredLogger }

final class SqsUpdateHandler[F[_]: {MonadThrow, Clock, UUIDGen, LoggerFactory}](
  telegram: TelegramClient[F],
  metrics: MetricsEmitter[F]
):
  import SqsUpdateHandler.*

  private val logger: SelfAwareStructuredLogger[F] = LoggerFactory[F].getLogger

  def handle(event: SqsEvent): F[SqsBatchResponse] =
    event.records
      .foldLeftM(BatchState.Empty)(handleRecord)
      .map(state => SqsBatchResponse(state.failures.toList))

  private def handleRecord(state: BatchState, record: SqsRecord): F[BatchState] =
    if record.messageGroupId.exists(state.failedGroups.contains) then
      for
        traceCtx <- TraceContext.fromHeaderOrNew[F](record.traceparent)
        skipCtx   = Map("sqs_message_id" -> record.messageId, "reason" -> "skipped_failed_group") ++
                      record.messageGroupId.map("message_group_id" -> _)
        _        <- logger
                      .addContext(traceCtx.correlationContext)
                      .debug(skipCtx)("Skipping SQS record from failed FIFO message group")
      yield state.recordFailure(record)
    else
      for
        traceCtx          <- TraceContext.fromHeaderOrNew[F](record.traceparent)
        (elapsed, result) <- Clock[F].timed(processRecord(record, traceCtx))
        _                 <- observe(record, result, traceCtx, elapsed)
      yield if result.shouldRetry then state.recordFailure(record) else state

  private def processRecord(record: SqsRecord, traceCtx: TraceContext): F[RecordResult] =
    TelegramUpdateDecoder.parse(record.body) match
      case Left(err)                              => RecordResult.InvalidPayload(err).pure[F]
      case Right(IncomingUpdate.Unsupported(id))  => RecordResult.UnsupportedUpdate(id).pure[F]
      case Right(msg: IncomingUpdate.TextMessage) => replyToTextMessage(msg, traceCtx)

  private def replyToTextMessage(
    msg: IncomingUpdate.TextMessage,
    traceCtx: TraceContext
  ): F[RecordResult] =
    for
      nowMillis    <- Clock[F].realTime.map(_.toMillis)
      e2eMs         = computeE2eLatencyMs(nowMillis, msg.meta.date)
      replyText     = msg.text.appendFooter(s"⏱ e2e: $e2eMs ms")
      outboundSpan <- traceCtx.childSpan[F]
      sendRes      <- telegram.sendMessage(SendMessageRequest(msg.meta.chat.id, replyText), outboundSpan).attempt
    yield sendRes.fold(
      {
        case err: TelegramSendError.PermanentClientError => RecordResult.PermanentRejection(msg, err)
        case err                                         => RecordResult.DeliveryFailed(msg, err)
      },
      _ => RecordResult.Replied(msg, e2eMs)
    )

  private def observe(
    record: SqsRecord,
    result: RecordResult,
    traceCtx: TraceContext,
    elapsed: FiniteDuration
  ): F[Unit] =
    val traceProps = traceCtx.correlationContext
    val reqLogger  = logger.addContext(traceProps)
    val sqsProp    = Map("sqs_message_id" -> record.messageId)

    result match
      case RecordResult.InvalidPayload(err) =>
        val logCtx = sqsProp + ("reason" -> parseErrorReason(err))
        reqLogger.warn(logCtx, err)("Malformed or non-update SQS payload ignored") *>
          BotMetrics.emitOutcome(metrics, result.outcome, elapsed, traceProps ++ sqsProp)

      case RecordResult.UnsupportedUpdate(updateId) =>
        val base = sqsProp + ("update_id" -> updateId.toString)
        reqLogger.info(base + ("reason" -> "unsupported_update"))("Unsupported Telegram update ignored") *>
          BotMetrics.emitOutcome(metrics, result.outcome, elapsed, traceProps ++ base)

      case RecordResult.PermanentRejection(msg, err) =>
        val base = sqsProp ++ metaContext(msg)
        reqLogger.warn(base + ("reason" -> s"telegram_http_${err.statusCode}"), err)(
          "Telegram rejected reply permanently; acknowledging SQS record"
        ) *>
          BotMetrics.emitOutcome(metrics, result.outcome, elapsed, traceProps ++ base)

      case RecordResult.Replied(msg, e2eMs) =>
        val props = sqsProp ++ metaContext(msg) + ("e2e_latency_ms" -> e2eMs.toString)
        reqLogger.info(props)("Echo reply sent to Telegram") *>
          BotMetrics.emitOutcome(metrics, result.outcome, elapsed, traceProps ++ props)

      case RecordResult.DeliveryFailed(msg, err) =>
        val base = sqsProp ++ metaContext(msg)
        reqLogger.error(base + ("reason" -> deliveryErrorReason(err)), err)(
          "Failed to send Telegram reply; reporting SQS batch item failure"
        ) *>
          BotMetrics.emitOutcome(metrics, result.outcome, elapsed, traceProps ++ base)

object SqsUpdateHandler:

  private val MaxSafeEpochSeconds: Long = Long.MaxValue / 1000L

  final private case class BatchState(
    failedGroups: Set[String],
    failures: Vector[BatchItemFailure]
  ):

    def recordFailure(record: SqsRecord): BatchState =
      copy(
        failedGroups = failedGroups ++ record.messageGroupId,
        failures = failures :+ BatchItemFailure(record.messageId)
      )

  private object BatchState:
    val Empty: BatchState = BatchState(Set.empty, Vector.empty)

  private enum RecordResult(val outcome: BotOutcome, val shouldRetry: Boolean):
    case InvalidPayload(err: UpdateParseError) extends RecordResult(BotOutcome.Ignored, shouldRetry = false)
    case UnsupportedUpdate(updateId: Long)     extends RecordResult(BotOutcome.Ignored, shouldRetry = false)

    case PermanentRejection(msg: IncomingUpdate.TextMessage, err: TelegramSendError.PermanentClientError)
        extends RecordResult(BotOutcome.Ignored, shouldRetry = false)

    case Replied(msg: IncomingUpdate.TextMessage, e2eMs: Long)
        extends RecordResult(BotOutcome.Replied, shouldRetry = false)

    case DeliveryFailed(msg: IncomingUpdate.TextMessage, cause: Throwable)
        extends RecordResult(BotOutcome.Error, shouldRetry = true)

  private def computeE2eLatencyMs(nowMillis: Long, dateEpochSeconds: Long): Long =
    if dateEpochSeconds <= 0L then math.max(0L, nowMillis)
    else if dateEpochSeconds >= MaxSafeEpochSeconds then 0L
    else math.max(0L, nowMillis - dateEpochSeconds * 1000L)

  private def metaContext(msg: IncomingUpdate.TextMessage): Map[String, String] =
    Map(
      "update_id" -> msg.updateId.toString,
      "chat_id"   -> msg.meta.chat.id.value.toString
    )

  private def parseErrorReason(err: UpdateParseError): String = err match
    case _: UpdateParseError.InvalidJson   => "invalid_json"
    case _: UpdateParseError.InvalidUpdate => "invalid_update"

  private def deliveryErrorReason(err: Throwable): String = err match
    case _: TelegramSendError.Unauthorized      => "telegram_unauthorized"
    case e: TelegramSendError.TransientApiError => s"telegram_http_${e.statusCode}"
    case _: TelegramSendError.TransportFailure  => "telegram_transport_failure"
    case _                                      => "unexpected_delivery_error"
