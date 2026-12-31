package dev.faustin0.bus.bot.observability

import java.util.UUID

import scala.concurrent.duration.*

import cats.Applicative
import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import org.typelevel.log4cats.LoggerFactory

object ObservabilityTestFixtures:

  def deterministicUUIDGen(uuids: List[UUID]): IO[UUIDGen[IO]] =
    Ref.of[IO, List[UUID]](uuids).map { ref =>
      new UUIDGen[IO]:
        override def randomUUID: IO[UUID] =
          ref.modify {
            case head :: tail => (tail, IO.pure(head))
            case Nil          => (Nil, IO.raiseError(new NoSuchElementException("No more deterministic UUIDs")))
          }.flatten
    }

  // Lightweight deterministic Clock[IO] avoids pulling in cats-effect-testkit just for fixed timestamps/latencies.
  def fixedClock(realTimeValue: FiniteDuration, monotonicValue: FiniteDuration = Duration.Zero): Clock[IO] =
    new Clock[IO]:
      override def applicative: Applicative[IO]  = Applicative[IO]
      override def monotonic: IO[FiniteDuration] = IO.pure(monotonicValue)
      override def realTime: IO[FiniteDuration]  = IO.pure(realTimeValue)

  def failingClock: Clock[IO] =
    new Clock[IO]:
      override def applicative: Applicative[IO]  = Applicative[IO]
      override def monotonic: IO[FiniteDuration] = IO.raiseError(new AssertionError("monotonic must not be called"))
      override def realTime: IO[FiniteDuration]  = IO.raiseError(new AssertionError("realTime must not be called"))

  def tickingClock(realTimeValue: FiniteDuration, monotonicTicks: List[FiniteDuration]): IO[Clock[IO]] =
    Ref.of[IO, List[FiniteDuration]](monotonicTicks).map { ref =>
      new Clock[IO]:
        override def applicative: Applicative[IO]  = Applicative[IO]
        override def realTime: IO[FiniteDuration]  = IO.pure(realTimeValue)
        override def monotonic: IO[FiniteDuration] =
          ref.modify {
            case head :: tail => (tail, head)
            case Nil          => (Nil, Duration.Zero)
          }
    }

  def recordingSink(ref: Ref[IO, Vector[String]]): LogSink[IO] =
    line => ref.update(_ :+ line)

  def recordingMetricsEmitter(ref: Ref[IO, Vector[EmfMetric]]): MetricsEmitter[IO] =
    metric => ref.update(_ :+ metric)

  // Lightweight no-op LoggerFactory avoids pulling in log4cats-noop in test dependencies.
  def noopLoggerFactory(using Clock[IO]): LoggerFactory[IO] =
    CloudWatchLoggerFactory.make[IO](ServiceInfo("test"), LogSink.noop[IO], LogLevel.Off)
