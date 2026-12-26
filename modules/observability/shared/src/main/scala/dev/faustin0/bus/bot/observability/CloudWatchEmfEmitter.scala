package dev.faustin0.bus.bot.observability

import cats.Monad
import cats.effect.Clock
import cats.syntax.all.*
import io.circe.Json

object CloudWatchEmfEmitter:

  private val ReservedKeys = Set("_aws", "level")

  def make[F[_]: Monad: Clock](sink: LogSink[F]): MetricsEmitter[F] =
    (metric: EmfMetric) =>
      // Use Clock[F].realTime.map(_.toMillis) rather than Clock[F].realTimeInstant so Scala.js
      // avoids pulling in scala-java-time while still producing exact epoch milliseconds.
      Clock[F].realTime.flatMap { now =>
        sink.writeLine(encodeEmf(now.toMillis, metric))
      }

  private def encodeEmf(timestampMillis: Long, metric: EmfMetric): String =
    val awsBlock = Json.obj(
      "Timestamp"         -> Json.fromLong(timestampMillis),
      "CloudWatchMetrics" -> Json.arr(
        Json.obj(
          "Namespace"  -> Json.fromString(metric.namespace),
          "Dimensions" -> Json.fromValues(
            metric.dimensionSets.toList.map(set => Json.fromValues(set.map(Json.fromString)))
          ),
          "Metrics"    -> Json.fromValues(
            metric.metrics.toList.map { datum =>
              Json.obj(
                "Name" -> Json.fromString(datum.name),
                "Unit" -> Json.fromString(datum.unit.wireName)
              )
            }
          )
        )
      )
    )

    val metricNames  = metric.metrics.toList.map(_.name).toSet
    val protectedKey = ReservedKeys ++ metric.dimensions.keySet ++ metricNames

    val dimensionFields = metric.dimensions.toList.sortBy(_._1).map { case (k, v) => k -> Json.fromString(v) }
    val metricFields    = metric.metrics.toList.map { datum =>
      datum.name -> Json.fromDouble(datum.value).getOrElse(Json.fromInt(0))
    }
    val propertyFields  = metric.properties.filterNot { case (k, _) => protectedKey.contains(k) }.toList
      .sortBy(_._1)
      .map { case (k, v) => k -> Json.fromString(v) }

    val fields: List[(String, Json)] =
      List(
        "_aws"  -> awsBlock,
        "level" -> Json.fromString("INFO")
      ) ++ dimensionFields ++ metricFields ++ propertyFields

    Json.fromFields(fields).noSpaces
