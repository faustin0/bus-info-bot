package dev.faustin0.bus.bot.observability

import cats.Applicative
import cats.data.NonEmptyList

enum EmfUnit(val wireName: String):
  case Count        extends EmfUnit("Count")
  case Milliseconds extends EmfUnit("Milliseconds")

final case class MetricDatum(name: String, value: Double, unit: EmfUnit)

final case class EmfMetric(
  namespace: String,
  dimensionSets: NonEmptyList[List[String]],
  dimensions: Map[String, String],
  metrics: NonEmptyList[MetricDatum],
  properties: Map[String, String] = Map.empty
)

trait MetricsEmitter[F[_]]:
  def emit(metric: EmfMetric): F[Unit]

object MetricsEmitter:
  def noop[F[_]: Applicative]: MetricsEmitter[F] = _ => Applicative[F].unit
