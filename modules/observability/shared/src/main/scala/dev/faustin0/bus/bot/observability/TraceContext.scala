package dev.faustin0.bus.bot.observability

import cats.{ Applicative, Functor }
import cats.effect.std.UUIDGen
import cats.syntax.all.*

final case class TraceContext(traceId: String, spanId: String, flags: String = "01"):
  def toTraceparent: String = s"00-$traceId-$spanId-$flags"

  def childSpan[F[_]: UUIDGen: Functor]: F[TraceContext] =
    TraceContext.randomHex(16).map(newSpan => copy(spanId = newSpan))

object TraceContext:

  private val Pattern     = """^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$""".r
  private val ZeroTraceId = "0" * 32
  private val ZeroSpanId  = "0" * 16

  def randomHex[F[_]: UUIDGen: Functor](len: Int): F[String] =
    UUIDGen[F].randomUUID.map(_.toString.replace("-", "").take(len))

  def fromHeaderOrNew[F[_]: UUIDGen: Applicative](header: Option[String]): F[TraceContext] =
    header.map(_.trim.toLowerCase) match
      case Some(Pattern(tId, sId, fl)) if tId != ZeroTraceId && sId != ZeroSpanId =>
        randomHex(16).map(newSpan => TraceContext(tId, newSpan, fl))
      case _                                                                      =>
        (randomHex(32), randomHex(16)).mapN((tId, sId) => TraceContext(tId, sId))
