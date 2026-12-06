val scala3Version = "3.10.1"
val http4sVersion = "0.23.39"
val circeVersion  = "0.14.17"
val doobieVersion = "1.0.0-RC12"

lazy val root = project
  .in(file("."))
  .settings(
    name := "business-search",
    version := "0.1.0-SNAPSHOT",

    scalaVersion := scala3Version,

    // Run the server in its own JVM so Ctrl-C stops it cleanly.
    run / fork := true,

    libraryDependencies ++= Seq(
      "org.http4s"     %% "http4s-ember-server" % http4sVersion,
      "org.http4s"     %% "http4s-ember-client" % http4sVersion,
      "org.http4s"     %% "http4s-dsl"          % http4sVersion,
      "org.http4s"     %% "http4s-circe"        % http4sVersion,
      "io.circe"       %% "circe-generic"       % circeVersion,
      "org.tpolecat"   %% "doobie-core"         % doobieVersion,
      "org.tpolecat"   %% "doobie-hikari"       % doobieVersion,
      "com.mysql"       % "mysql-connector-j"   % "9.7.0",
      "ch.qos.logback"  % "logback-classic"     % "1.6.8" % Runtime,
      "org.scalameta"  %% "munit"               % "1.3.6" % Test,
      "org.typelevel"  %% "munit-cats-effect"   % "2.2.1" % Test
    )
  )

// Integration tests: the real HTTP routes and repository against a throwaway MySQL
// started with Testcontainers. Needs Docker. Run with `sbt it/test`
// (`sbt test` still runs only the fast unit tests of the root project).
lazy val it = project
  .in(file("it"))
  .dependsOn(root)
  .settings(
    name := "business-search-it",
    scalaVersion := scala3Version,
    publish / skip := true,
    Test / fork := true,
    // Lets the tests find docker/mysql/** so the container uses the same schema as docker-compose.
    Test / javaOptions += s"-Dbusiness-search.root=${(ThisBuild / baseDirectory).value.getAbsolutePath}",
    libraryDependencies ++= Seq(
      "org.testcontainers" % "testcontainers-mysql" % "2.0.5" % Test,
      "org.scalameta"     %% "munit"                % "1.3.6" % Test,
      "org.typelevel"     %% "munit-cats-effect"    % "2.2.1" % Test,
      "ch.qos.logback"     % "logback-classic"      % "1.6.8" % Test
    )
  )

// ------------------------------------------------------------------ indexer --
// Spark Structured Streaming job: Debezium change events in Redpanda -> OpenSearch.
// Spark has no Scala 3 build and supports Java 17/21 (not 25), so this is a separate
// Scala 2.13 project whose run/test JVM uses JDK 21. Run with `sbt indexer/run`.
val sparkVersion = "4.3.0"

// JDK for the Spark JVM: $SPARK_JAVA_HOME, else the JDK 21 that macOS knows about, else sbt's own JDK.
lazy val sparkJavaHome: Option[File] =
  sys.env.get("SPARK_JAVA_HOME").map(file).orElse {
    scala.util.Try(scala.sys.process.Process(Seq("/usr/libexec/java_home", "-v", "21")).!!.trim)
      .toOption
      .filter(_.nonEmpty)
      .map(file)
  }

// The module opens Spark's own launcher adds on Java 17+.
lazy val sparkJavaOptions = Seq(
  "-Xmx1g",
  "-XX:+IgnoreUnrecognizedVMOptions",
  "--add-opens=java.base/java.lang=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
  "--add-opens=java.base/java.io=ALL-UNNAMED",
  "--add-opens=java.base/java.net=ALL-UNNAMED",
  "--add-opens=java.base/java.nio=ALL-UNNAMED",
  "--add-opens=java.base/java.util=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
  "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
  "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
  "-Djdk.reflect.useDirectMethodHandle=false",
  "-Dio.netty.tryReflectionSetAccessible=true"
)

lazy val indexer = project
  .in(file("indexer"))
  .settings(
    name := "business-indexer",
    scalaVersion := "2.13.18",
    scalacOptions ++= Seq("-deprecation", "-feature"),
    publish / skip := true,
    run / fork := true,
    Test / fork := true,
    run / javaHome := sparkJavaHome,
    Test / javaHome := sparkJavaHome,
    run / javaOptions ++= sparkJavaOptions,
    Test / javaOptions ++= sparkJavaOptions,
    // Lets the container tests find docker/** (MySQL schema, OpenSearch index template).
    Test / javaOptions += s"-Dbusiness-search.root=${(ThisBuild / baseDirectory).value.getAbsolutePath}",
    libraryDependencies ++= Seq(
      "org.apache.spark"   %% "spark-sql"            % sparkVersion,
      "org.apache.spark"   %% "spark-sql-kafka-0-10" % sparkVersion,
      // Review text is read from MySQL when a business document is written.
      "com.mysql"           % "mysql-connector-j"    % "9.7.0",
      "org.scalameta"      %% "munit"                % "1.3.6" % Test,
      "org.testcontainers"  % "testcontainers-mysql" % "2.0.5" % Test
    )
  )

// ----------------------------------------------------------------- importer --
// Spark batch job: one area of Overture Places (public GeoParquet on S3) -> the batch API.
// Same Scala 2.13 / JDK 21 setup as the indexer. Run with `sbt importer/run` (see README).
lazy val importer = project
  .in(file("importer"))
  .settings(
    name := "business-importer",
    scalaVersion := "2.13.18",
    scalacOptions ++= Seq("-deprecation", "-feature"),
    publish / skip := true,
    run / fork := true,
    Test / fork := true,
    run / javaHome := sparkJavaHome,
    Test / javaHome := sparkJavaHome,
    run / javaOptions ++= sparkJavaOptions,
    Test / javaOptions ++= sparkJavaOptions,
    // Pass IMPORT_* / API_URL through to the forked JVM.
    run / envVars := sys.env.filter { case (k, _) => k.startsWith("IMPORT_") || k == "API_URL" },
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-sql"  % sparkVersion,
      // s3a:// for the Overture bucket. Must match the Hadoop that Spark ships (hadoop-client-api);
      // brings the AWS SDK v2 bundle with it.
      "org.apache.hadoop" % "hadoop-aws" % "3.5.0",
      "org.scalameta"    %% "munit"      % "1.3.6" % Test
    )
  )
