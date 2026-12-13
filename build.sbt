import Dependencies._
import org.scalajs.jsenv.nodejs.NodeJSEnv
import org.scalajs.linker.interface.OutputPatterns
import org.typelevel.sbt.tpolecat._

inThisBuild(
  List(
    version                    := "0.1.0-SNAPSHOT",
    organization               := "dev.faustin0",
    developers                 := List(
      Developer("faustin0", "Fausto Di Natale", "", url("https://github.com/faustin0"))
    ),
    homepage                   := Some(url("https://github.com/faustin0/bus-info-bot")),
    licenses += ("MIT", url("http://opensource.org/licenses/MIT")),
    pomIncludeRepository       := { _ => false },
    tpolecatDefaultOptionsMode := CiMode
  )
)

lazy val scala213Settings = Seq(
  scalaVersion := "2.13.18",
  addCompilerPlugin("org.typelevel" %% "kind-projector"     % kindProjectorV cross CrossVersion.full),
  addCompilerPlugin("com.olegpy"    %% "better-monadic-for" % betterMonadicForV),
  scalacOptions ++= Seq(
    "-feature",
    "-deprecation",
    "-unchecked",
    "-language:postfixOps",
    "-language:higherKinds",
    "-Xfatal-warnings"
  )
)

lazy val scala3JsSettings = Seq(
  scalaVersion                    := "3.3.9",
  scalaJSUseMainModuleInitializer := false,
  scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)
    .withOutputPatterns(OutputPatterns.fromJSFile("index.mjs")))
)

lazy val root = (project in file("."))
  .disablePlugins(TpolecatPlugin)
  .aggregate(pollingBot, lambdaIngest)
  .settings(
    name           := "bus-info-bot",
    publish / skip := true
  )

lazy val pollingBot = Project("polling-bot", file("modules/polling-bot"))
  .disablePlugins(TpolecatPlugin)
  .enablePlugins(LauncherJarPlugin)
  .settings(
    scala213Settings,
    name                    := "polling-bot",
    executableScriptName    := "bus-info-bot",
    Test / fork             := true,
    Universal / packageName := "bus-info-bot",
    libraryDependencies ++= pollingBotDependencies ++ pollingBotTestDependencies
  )

lazy val lambdaIngest = Project("lambda-ingest", file("modules/lambda-ingest"))
  .enablePlugins(ScalaJSPlugin, TpolecatPlugin)
  .settings(
    scala3JsSettings,
    name         := "lambda-ingest",
    Test / jsEnv := new NodeJSEnv(
      NodeJSEnv
        .Config()
        .withArgs(List("--import", (baseDirectory.value / "src/test/js/register-aws-stub.mjs").toURI.toString))
    ),
    libraryDependencies ++= lambdaIngestDependencies.value ++ lambdaIngestTestDependencies.value
  )
