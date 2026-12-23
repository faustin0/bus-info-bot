package dev.faustin0.bus.bot.ingest

import cats.MonadThrow
import cats.syntax.all.*

final class WebhookHandler[F[_]: MonadThrow](
  expectedSecret: String,
  publisher: SqsPublisher[F],
  logger: IngestLogger[F]
):

  def handle(request: WebhookRequest): F[HttpResponse] =
    SecretVerifier.verify(request.headers, expectedSecret) match
      case Left(err) =>
        logger
          .warn(s"Rejecting unauthorized webhook request: $err")
          .as(HttpResponse(403, "Forbidden"))
      case Right(_)  =>
        TelegramUpdateParser.parse(request.rawBody) match
          case Left(err)   =>
            logger.warn(s"Ignoring invalid Telegram update: $err").as(HttpResponse(200, "Ignored"))
          case Right(meta) =>
            val message = SqsMessage(
              body = request.rawBody,
              groupId = meta.chatId.getOrElse(s"update-${meta.updateId}"),
              deduplicationId = meta.updateId.toString
            )
            publisher
              .publish(message)
              .as(HttpResponse(200, "OK"))
              .handleErrorWith { err =>
                logger
                  .error(s"Failed to publish update ${meta.updateId} to SQS", err)
                  .as(HttpResponse(500, "Internal Error"))
              }
