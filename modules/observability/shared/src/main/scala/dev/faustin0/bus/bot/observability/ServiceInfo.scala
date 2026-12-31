package dev.faustin0.bus.bot.observability

final case class ServiceInfo private (name: String, version: Option[String])

object ServiceInfo:

  def apply(name: String, version: Option[String] = None): ServiceInfo =
    new ServiceInfo(name.trim, version.map(_.trim).filter(_.nonEmpty))
