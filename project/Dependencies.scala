import sbt.*

object Dependencies {
  val catsEffectVersion          = "3.7.1"
  val http4sVersion              = "0.23.39"
  val http4sDomVersion           = "0.2.12"
  val testcontainersScalaVersion = "0.44.1"
  val kindProjectorV             = "0.13.4"
  val betterMonadicForV          = "0.3.1"
  val circeVersion               = "0.14.17"
  val dynamodbVersion            = "2.60.4"
  val log4catsVersion            = "2.8.0"
  val canoeVersion               = "0.6.0"
  val fs2Version                 = "3.16.0"
  val log4j2Version              = "2.26.1"
  val scalatestVersion           = "3.2.20"
  val catsEffectTestingVersion   = "1.8.0"
  val mockServerVersion          = "5.15.0"
  val munitCatsEffectVersion     = "2.2.1"

  lazy val pollingBotDependencies = Seq(
    "org.typelevel"           %% "cats-effect"                % catsEffectVersion,
    "org.http4s"              %% "http4s-dsl"                 % http4sVersion,
    "org.http4s"              %% "http4s-ember-client"        % http4sVersion,
    "org.http4s"              %% "http4s-circe"               % http4sVersion,
    "io.circe"                %% "circe-generic"              % circeVersion,
    "io.circe"                %% "circe-literal"              % circeVersion,
    "software.amazon.awssdk"   % "dynamodb"                   % dynamodbVersion,
    "org.augustjune"          %% "canoe"                      % canoeVersion,
    "co.fs2"                  %% "fs2-core"                   % fs2Version,
    "org.typelevel"           %% "log4cats-slf4j"             % log4catsVersion,
    "org.apache.logging.log4j" % "log4j-layout-template-json" % log4j2Version % Runtime,
    "org.apache.logging.log4j" % "log4j-api"                  % log4j2Version % Runtime,
    "org.apache.logging.log4j" % "log4j-slf4j2-impl"          % log4j2Version % Runtime
  )

  lazy val pollingBotTestDependencies = Seq(
    "org.scalatest"  %% "scalatest"                       % scalatestVersion           % Test,
    "com.dimafeng"   %% "testcontainers-scala-mockserver" % testcontainersScalaVersion % Test,
    "com.dimafeng"   %% "testcontainers-scala-scalatest"  % testcontainersScalaVersion % Test,
    "org.mock-server" % "mockserver-client-java"          % mockServerVersion          % Test,
    "org.typelevel"  %% "cats-effect-testing-scalatest"   % catsEffectTestingVersion   % Test,
    "org.typelevel"  %% "cats-effect-laws"                % catsEffectVersion          % Test
  )

  lazy val observabilityDependencies = Seq(
    "org.typelevel" %% "cats-effect"   % catsEffectVersion,
    "org.typelevel" %% "log4cats-core" % log4catsVersion,
    "io.circe"      %% "circe-core"    % circeVersion
  )

  lazy val observabilityTestDependencies = Seq(
    "io.circe"      %% "circe-parser"      % circeVersion           % Test,
    "io.circe"      %% "circe-literal"     % circeVersion           % Test,
    "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test
  )

  lazy val lambdaIngestDependencies = Seq(
    "org.typelevel" %% "cats-effect"  % catsEffectVersion,
    "io.circe"      %% "circe-core"   % circeVersion,
    "io.circe"      %% "circe-parser" % circeVersion
  )

  lazy val lambdaIngestTestDependencies = Seq(
    "io.circe"      %% "circe-literal"     % circeVersion           % Test,
    "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test
  )

  lazy val lambdaBotDependencies = Seq(
    "org.typelevel" %% "cats-effect"   % catsEffectVersion,
    "org.typelevel" %% "log4cats-core" % log4catsVersion,
    "org.http4s"    %% "http4s-client" % http4sVersion,
    "org.http4s"    %% "http4s-circe"  % http4sVersion,
    "org.http4s"    %% "http4s-dom"    % http4sDomVersion,
    "io.circe"      %% "circe-core"    % circeVersion,
    "io.circe"      %% "circe-parser"  % circeVersion
  )

  lazy val lambdaBotTestDependencies = Seq(
    "io.circe"      %% "circe-literal"     % circeVersion           % Test,
    "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test
  )

}
