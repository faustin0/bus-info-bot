package dev.faustin0.bus.bot.observability

import cats.effect.Clock
import cats.syntax.all.*
import io.circe.{ Encoder, Json }
import io.circe.syntax.*
import cats.MonadThrow

object CloudWatchEmfEmitter:

  private val ReservedKeys         = Set("_aws", "level")
  private val MaxDimensionsPerSet  = 30
  private val MaxMetricsPerPayload = 100

  private given Encoder[MetricDatum] = Encoder.instance { datum =>
    Json.obj(
      "Name" -> datum.name.asJson,
      "Unit" -> datum.unit.wireName.asJson
    )
  }

  def make[F[_]: {MonadThrow, Clock}](sink: LogSink[F]): MetricsEmitter[F] =
    (metric: EmfMetric) =>
      // Use Clock[F].realTime.map(_.toMillis) rather than Clock[F].realTimeInstant so Scala.js
      // avoids pulling in scala-java-time while still producing exact epoch milliseconds.
      Clock[F].realTime.flatMap { now =>
        val line = encodeEmf(now.toMillis, metric).fold(
          reason => s"Invalid EMF metric dropped: $reason",
          identity
        )
        sink.writeLine(line)
      }
        .handleError(_ => ()) // Best-effort: don't fail the caller if the log sink fails. it should never happen

  private def encodeEmf(timestampMillis: Long, metric: EmfMetric): Either[String, String] =
    val namespace = metric.namespace.trim
    val validDims = metric.dimensions.filter { (k, v) =>
      k.trim.nonEmpty && v.trim.nonEmpty && !ReservedKeys.contains(k)
    }

    val validMetrics = metric.metrics.toList
      .filter(d => d.name.trim.nonEmpty && !ReservedKeys.contains(d.name) && !validDims.contains(d.name))
      .distinctBy(_.name)
      .take(MaxMetricsPerPayload)

    val metricFields = validMetrics.flatMap(d => Json.fromDouble(d.value).map(d.name -> _))

    if namespace.isEmpty then Left(s"blank namespace for metrics [${metric.metrics.toList.map(_.name).mkString(", ")}]")
    else if metricFields.isEmpty then
      Left(
        s"no valid metric datums in namespace '$namespace' (input=[${metric.metrics.toList.map(_.name).mkString(", ")}])"
      )
    else
      val validDimSets = metric.dimensionSets.toList
        .map(_.filter(validDims.contains).distinct.take(MaxDimensionsPerSet))
        .distinct

      val awsBlock = Json.obj(
        "Timestamp"         -> timestampMillis.asJson,
        "CloudWatchMetrics" -> Json.arr(
          Json.obj(
            "Namespace"  -> namespace.asJson,
            "Dimensions" -> validDimSets.asJson,
            "Metrics"    -> validMetrics.asJson
          )
        )
      )

      val protectedKeys   = ReservedKeys ++ validDims.keySet ++ validMetrics.map(_.name)
      val dimensionFields = validDims.toList.sortBy(_._1).map((k, v) => k -> v.asJson)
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

      Right(Json.fromFields(fields).noSpaces)
