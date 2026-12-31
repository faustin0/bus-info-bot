package dev.faustin0.bus.bot.observability

import cats.{ Applicative, Functor }
import cats.effect.std.UUIDGen
import cats.syntax.all.*

final case class TraceContext private (traceId: String, spanId: String, flags: String):
  def toTraceparent: String = s"00-$traceId-$spanId-$flags"

  /** Correlation fields for structured logs (`logger.addContext`) and EMF `properties`. */
  def correlationContext: Map[String, String] =
    Map(CorrelationKeys.TraceId -> traceId, CorrelationKeys.SpanId -> spanId)

  def childSpan[F[_]: {UUIDGen, Functor}]: F[TraceContext] =
    TraceContext.randomSpanId[F].map(newSpan => new TraceContext(traceId, newSpan, flags))

object TraceContext:

  private val TraceIdPattern = """^[0-9a-f]{32}$""".r
  private val SpanIdPattern  = """^[0-9a-f]{16}$""".r
  private val FlagsPattern   = """^[0-9a-f]{2}$""".r
  private val HeaderPattern  = """^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$""".r
  private val ZeroTraceId    = "0" * 32
  private val ZeroSpanId     = "0" * 16
  private val DefaultFlags   = "01"

  def of(traceId: String, spanId: String, flags: String = DefaultFlags): Option[TraceContext] =
    val normTrace = traceId.trim.toLowerCase
    val normSpan  = spanId.trim.toLowerCase
    val normFlags = flags.trim.toLowerCase
    Option.when(
      TraceIdPattern.matches(normTrace) &&
        normTrace != ZeroTraceId &&
        SpanIdPattern.matches(normSpan) &&
        normSpan != ZeroSpanId &&
        FlagsPattern.matches(normFlags)
    )(new TraceContext(normTrace, normSpan, normFlags))

  // Derive hex IDs from Cats Effect's `UUIDGen[F]` to stay pure, deterministic in tests, and dependency-free
  // on Scala.js without pulling in a JS crypto facade (note UUIDv4 fixes 6 version/variant bits).
  private def randomTraceId[F[_]: UUIDGen: Functor]: F[String] =
    UUIDGen[F].randomUUID.map(_.toString.replace("-", ""))

  private def randomSpanId[F[_]: UUIDGen: Functor]: F[String] =
    UUIDGen[F].randomUUID.map(_.toString.replace("-", "").take(16))

  def fromHeaderOrNew[F[_]: UUIDGen: Applicative](header: Option[String]): F[TraceContext] =
    header.map(_.trim.toLowerCase) match
      case Some(HeaderPattern(tId, sId, fl)) if tId != ZeroTraceId && sId != ZeroSpanId =>
        randomSpanId[F].map(newSpan => new TraceContext(tId, newSpan, fl))
      case _                                                                            =>
        (randomTraceId[F], randomSpanId[F]).mapN((tId, sId) => new TraceContext(tId, sId, DefaultFlags))
