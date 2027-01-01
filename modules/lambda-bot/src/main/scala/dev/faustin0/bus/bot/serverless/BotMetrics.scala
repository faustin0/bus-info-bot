package dev.faustin0.bus.bot.serverless

import scala.concurrent.duration.FiniteDuration

import cats.Apply
import cats.data.NonEmptyList
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.{ EmfMetric, MetricDatum, MetricsEmitter }

object BotMetrics:

  private val OutcomeDimensionSets: NonEmptyList[List[String]] =
    NonEmptyList.of(List("Service", "Outcome"))

  private val ServiceDimensionSets: NonEmptyList[List[String]] =
    NonEmptyList.of(List("Service"))

  // Split count (by Service + Outcome) and latency (by Service only) so CloudWatch creates
  // at most 4 custom metric streams for lambda-bot (staying within the 10-metric Always Free tier),
  // while keeping Outcome as a top-level EMF property on the latency line for Logs Insights queries.
  def emitOutcome[F[_]: Apply](
    metrics: MetricsEmitter[F],
    outcome: BotOutcome,
    elapsed: FiniteDuration,
    properties: Map[String, String] = Map.empty
  ): F[Unit] =
    val countMetric   = EmfMetric(
      namespace = Configs.MetricsNamespace,
      dimensionSets = OutcomeDimensionSets,
      dimensions = Map("Service" -> Configs.ServiceName, "Outcome" -> outcome.value),
      metrics = NonEmptyList.of(MetricDatum.count("BotUpdates")),
      properties = properties
    )
    val latencyMetric = EmfMetric(
      namespace = Configs.MetricsNamespace,
      dimensionSets = ServiceDimensionSets,
      dimensions = Map("Service" -> Configs.ServiceName),
      metrics = NonEmptyList.of(MetricDatum.milliseconds("BotLatencyMs", elapsed)),
      properties = properties + ("Outcome" -> outcome.value)
    )
    metrics.emit(countMetric) *> metrics.emit(latencyMetric)
