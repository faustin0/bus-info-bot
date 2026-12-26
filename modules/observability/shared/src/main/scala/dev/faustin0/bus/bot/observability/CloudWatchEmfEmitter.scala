package dev.faustin0.bus.bot.observability

import cats.Monad
import cats.effect.Clock
import cats.syntax.all.*
import io.circe.{ Encoder, Json }
import io.circe.syntax.*

object CloudWatchEmfEmitter:

  private val ReservedKeys = Set("_aws", "level")

  private given Encoder[MetricDatum] = Encoder.instance { datum =>
    Json.obj(
      "Name" -> datum.name.asJson,
      "Unit" -> datum.unit.wireName.asJson
    )
  }

  def make[F[_]: Monad: Clock](sink: LogSink[F]): MetricsEmitter[F] =
    (metric: EmfMetric) =>
      // Use Clock[F].realTime.map(_.toMillis) rather than Clock[F].realTimeInstant so Scala.js
      // avoids pulling in scala-java-time while still producing exact epoch milliseconds.
      Clock[F].realTime.flatMap { now =>
        sink.writeLine(encodeEmf(now.toMillis, metric))
      }

  private def encodeEmf(timestampMillis: Long, metric: EmfMetric): String =
    val awsBlock = Json.obj(
      "Timestamp"         -> timestampMillis.asJson,
      "CloudWatchMetrics" -> Json.arr(
        Json.obj(
          "Namespace"  -> metric.namespace.asJson,
          "Dimensions" -> metric.dimensionSets.asJson,
          "Metrics"    -> metric.metrics.asJson
        )
      )
    )

    val protectedKeys = ReservedKeys ++ metric.dimensions.keySet ++ metric.metrics.toList.map(_.name)

    val dimensionFields = metric.dimensions.toList.sortBy(_._1).map((k, v) => k -> v.asJson)
    val metricFields    = metric.metrics.toList.map { datum =>
      datum.name -> Json.fromDouble(datum.value).getOrElse(0.asJson)
    }
    val propertyFields  = metric.properties
      .removedAll(protectedKeys)
      .toList
      .sortBy(_._1)
      .map((k, v) => k -> v.asJson)

    val fields: List[(String, Json)] =
      List("_aws" -> awsBlock, "level" -> "INFO".asJson) ++
        dimensionFields ++
        metricFields ++
        propertyFields

    Json.fromFields(fields).noSpaces
