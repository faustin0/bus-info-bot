package dev.faustin0.bus.bot.serverless

import scala.util.control.NonFatal

import cats.effect.Concurrent
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.TraceContext
import io.circe.{ Decoder, Encoder, Json, ParsingFailure }
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.{ Header, Headers, Method, Request, Uri }
import org.http4s.circe.jsonEncoder
import org.http4s.client.Client
import org.http4s.implicits.uri
import org.typelevel.ci.*

object Http4sTelegramClient:

  val DefaultBaseUri: Uri = uri"https://api.telegram.org"

  final private case class TelegramEnvelope(
    ok: Boolean,
    description: Option[String],
    retryAfterSeconds: Option[Int]
  )

  private object TelegramEnvelope:

    private val descriptionDecoder: Decoder[Option[String]] =
      Decoder[String]
        .map(_.trim)
        .ensure(_.nonEmpty, "empty description")
        .at("description")
        .map(Some(_))
        .handleError(_ => None)

    private val retryAfterDecoder: Decoder[Option[Int]] =
      Decoder[Int]
        .at("retry_after")
        .at("parameters")
        .map(Some(_))
        .handleError(_ => None)

    given Decoder[TelegramEnvelope] =
      (
        Decoder[Boolean].at("ok"),
        descriptionDecoder,
        retryAfterDecoder
      ).mapN(TelegramEnvelope.apply)

  private given Encoder[SendMessageRequest] = Encoder.instance { req =>
    Json
      .obj(
        "chat_id"          -> req.chatId.value.asJson,
        "text"             -> req.text.value.asJson,
        "reply_parameters" -> req.replyToMessageId.map { mid =>
          Json.obj(
            "message_id"                  -> mid.value.asJson,
            "allow_sending_without_reply" -> true.asJson
          )
        }.asJson
      )
      .dropNullValues
  }

  def make[F[_]: Concurrent](
    client: Client[F],
    botToken: BotToken,
    baseUri: Uri = DefaultBaseUri
  ): TelegramClient[F] =
    (request: SendMessageRequest, traceCtx: TraceContext) =>
      val httpReq = Request[F](
        method = Method.POST,
        uri = botToken.endpointUri(baseUri, "sendMessage"),
        headers = Headers(Header.Raw(ci"traceparent", traceCtx.toTraceparent))
      ).withEntity(request.asJson)

      client
        .run(httpReq)
        .use { response =>
          response.bodyText.compile.string.flatMap { body =>
            val statusCode = response.status.code
            val envelope   = decode[TelegramEnvelope](body)
            if response.status.isSuccess then
              envelope match
                case Right(env) if env.ok => Concurrent[F].unit
                case Right(env)           =>
                  Concurrent[F].raiseError(
                    classifyHttpFailure(statusCode, env.description, env.retryAfterSeconds, botToken)
                  )
                case Left(decodeErr)      =>
                  val underlying = decodeErr match
                    case pf: ParsingFailure => Option(pf.underlying).getOrElse(pf)
                    case df                 => df
                  Concurrent[F].raiseError(
                    TelegramSendError.TransientApiError(
                      statusCode,
                      "Malformed Telegram API response",
                      None,
                      Some(underlying.scrubMessages(botToken.scrub))
                    )
                  )
            else
              val envOpt = envelope.toOption
              Concurrent[F].raiseError(
                classifyHttpFailure(
                  statusCode,
                  envOpt.flatMap(_.description),
                  envOpt.flatMap(_.retryAfterSeconds),
                  botToken
                )
              )
          }
        }
        .adaptError {
          case err: TelegramSendError => err
          case NonFatal(err)          =>
            val raw = Option(err.getMessage).map(_.trim).filter(_.nonEmpty).getOrElse(err.getClass.getSimpleName)
            TelegramSendError.TransportFailure(botToken.scrub(raw), Some(err.scrubMessages(botToken.scrub)))
        }

  // Only exception messages (e.g. http4s-dom FetchClient's TimeoutException with req.uri) can
  // contain the Telegram bot token URL; stack frames are copied untouched.
  extension (err: Throwable)

    private[serverless] def scrubMessages(scrub: String => String): Throwable =
      def loop(current: Throwable, seen: List[Throwable]): Throwable =
        val nextSeen  = current :: seen
        val className = current.getClass.getName
        val detail    = Option(current.getMessage)
          .map(_.trim)
          .filter(_.nonEmpty)
          .fold(className)(m => s"$className: ${scrub(m)}")
        val nextCause = Option(current.getCause)
          .filterNot(c => nextSeen.exists(_ eq c))
          .map(c => loop(c, nextSeen))
        val copy      = new RuntimeException(detail, nextCause.orNull):
          override def fillInStackTrace(): Throwable = this
        Option(current.getStackTrace).foreach(copy.setStackTrace)
        Option(current.getSuppressed).foreach { suppressed =>
          suppressed.foreach(s => if !nextSeen.exists(_ eq s) then copy.addSuppressed(loop(s, nextSeen)))
        }
        copy

      loop(err, Nil)

  private def classifyHttpFailure(
    statusCode: Int,
    description: Option[String],
    retryAfterSeconds: Option[Int],
    botToken: BotToken
  ): TelegramSendError =
    val safeDescription = botToken.scrub(description.getOrElse(s"HTTP $statusCode"))
    statusCode match
      case 401                   => TelegramSendError.Unauthorized(safeDescription)
      case 404 | 408 | 425 | 429 =>
        TelegramSendError.TransientApiError(statusCode, safeDescription, retryAfterSeconds)
      case code if code >= 500   => TelegramSendError.TransientApiError(code, safeDescription, retryAfterSeconds)
      case code if code >= 400   => TelegramSendError.PermanentClientError(code, safeDescription)
      case code                  => TelegramSendError.TransientApiError(code, safeDescription, retryAfterSeconds)
