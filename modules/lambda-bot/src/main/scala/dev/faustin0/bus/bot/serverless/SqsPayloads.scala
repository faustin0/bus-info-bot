package dev.faustin0.bus.bot.serverless

import cats.syntax.all.*
import io.circe.{ Decoder, Encoder, Json }
import io.circe.syntax.*

final case class SqsRecord(
  messageId: String,
  body: String,
  messageGroupId: Option[String] = None,
  traceparent: Option[String] = None
)

object SqsRecord:

  private val messageIdDecoder: Decoder[String] =
    Decoder[String]
      .map(_.trim)
      .ensure(_.nonEmpty, "empty messageId")
      .at("messageId")

  private val messageGroupIdDecoder: Decoder[Option[String]] =
    Decoder[String]
      .map(_.trim)
      .ensure(_.nonEmpty, "empty MessageGroupId")
      .at("MessageGroupId")
      .at("attributes")
      .map(Some(_))
      .handleError(_ => None)

  private val traceparentValueDecoder: Decoder[String] =
    Decoder[String]
      .at("stringValue")
      .or(Decoder[String].at("StringValue"))
      .map(_.trim)
      .ensure(_.nonEmpty, "empty traceparent")

  private val traceparentDecoder: Decoder[Option[String]] =
    Decoder[Map[String, Json]]
      .at("messageAttributes")
      .emap { attrs =>
        attrs.collectFirst { case (k, v) if k.equalsIgnoreCase("traceparent") => v }
          .toRight("missing traceparent")
          .flatMap(traceparentValueDecoder.decodeJson(_).leftMap(_.message))
      }
      .map(Some(_))
      .handleError(_ => None)

  given Decoder[SqsRecord] =
    (
      messageIdDecoder,
      Decoder[String].at("body"),
      messageGroupIdDecoder,
      traceparentDecoder
    ).mapN(SqsRecord.apply)

final case class SqsEvent(records: List[SqsRecord])

object SqsEvent:

  given Decoder[SqsEvent] =
    Decoder[List[SqsRecord]].at("Records").map(SqsEvent.apply)

final case class BatchItemFailure(itemIdentifier: String)

object BatchItemFailure:

  given Encoder[BatchItemFailure] = Encoder.instance { failure =>
    Json.obj("itemIdentifier" -> failure.itemIdentifier.asJson)
  }

final case class SqsBatchResponse(batchItemFailures: List[BatchItemFailure])

object SqsBatchResponse:
  val Empty: SqsBatchResponse = SqsBatchResponse(Nil)

  given Encoder[SqsBatchResponse] = Encoder.instance { response =>
    Json.obj("batchItemFailures" -> response.batchItemFailures.asJson)
  }
