package dev.faustin0.bus.bot.serverless.edge

import scala.concurrent.duration.*
import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

import cats.effect.{ Clock, Deferred, IO, Ref }
import cats.effect.unsafe.implicits.global
import dev.faustin0.bus.bot.observability.{ LogSink, PlatformLogSink }
import dev.faustin0.bus.bot.serverless.{ BotRuntime, SqsEvent }
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.dom.FetchClientBuilder
import org.scalajs.dom.RequestRedirect

@js.native
trait JsLambdaContext extends js.Object:
  def awsRequestId: js.UndefOr[String] = js.native

/** Thin Scala.js Lambda shim designed to be replaced directly by Typelevel Feral's
  * `IOLambda[SqsEvent, SqsBatchResponse]` delegating to [[BotRuntime.resource]] once released.
  */
object LambdaEntrypoint:

  private type InitDeferred = Deferred[IO, Either[Throwable, BotRuntime.InvocationHandler[IO]]]

  private val logSink: LogSink[IO] = PlatformLogSink.stdout[IO]

  // Single-flight cold-start cache; FetchClientBuilder.resource has a no-op finalizer (Node 24
  // global fetch manages pooling), and Feral's IOLambda.init will replace this shim directly.
  private val handlerCache: Ref[IO, Option[InitDeferred]] = Ref.unsafe(None)

  private val clientResource =
    FetchClientBuilder[IO]
      .withRequestTimeout(4.seconds)
      .withRedirect(RequestRedirect.error)
      .withoutStreamingRequests
      .resource

  private def loadHandler: IO[BotRuntime.InvocationHandler[IO]] =
    Deferred[IO, Either[Throwable, BotRuntime.InvocationHandler[IO]]].flatMap { fresh =>
      handlerCache.modify {
        case some @ Some(existing) => (some, existing.get.rethrow)
        case None                  =>
          val init = BotRuntime
            .resource[IO](clientResource, logSink)
            .allocated
            .map(_._1)
            .attempt
            .flatTap { res =>
              val clearOnFailure = if res.isLeft then handlerCache.set(None) else IO.unit
              clearOnFailure *> fresh.complete(res).void
            }
            .rethrow
          (Some(fresh), init)
      }.flatten
    }

  private def runInvocation(event: js.Any, invocationId: Option[String]): IO[js.Any] =
    for
      invoke    <- loadHandler
      eventJson <- IO(Option(js.JSON.stringify(event)).filterNot(js.isUndefined))
                     .flatMap(IO.fromOption(_)(new IllegalArgumentException("Missing SQS event payload")))
      sqsEvent  <- IO.fromEither(decode[SqsEvent](eventJson))
      response  <- invoke(sqsEvent, invocationId)
    yield js.JSON.parse(response.asJson.noSpaces)

  private def program(event: js.Any, context: js.UndefOr[JsLambdaContext]): IO[js.Any] =
    val invocationId = Option(context.orNull)
      .flatMap(ctx => Option(ctx.awsRequestId.orNull))
      .map(_.trim)
      .filter(_.nonEmpty)

    Clock[IO].timed(runInvocation(event, invocationId).attempt).flatMap {
      case (_, Right(responseObj)) => IO.pure(responseObj)
      case (elapsed, Left(err))    =>
        BotRuntime.recordUnhandledFailure[IO](logSink, invocationId, elapsed, err) *> IO.raiseError(err)
    }

  @JSExportTopLevel("handler")
  def handler(event: js.Any, context: js.UndefOr[JsLambdaContext]): js.Promise[js.Any] =
    program(event, context).unsafeToPromise()
