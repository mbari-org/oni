/*
 * Copyright 2024 Monterey Bay Aquarium Research Institute
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.mbari.oni

import io.vertx.core.http.HttpServerOptions
import io.vertx.core.{Vertx, VertxOptions}
import io.vertx.ext.web.Router
import org.mbari.oni.config.AppConfig
import org.mbari.oni.etc.jdk.Loggers
import org.mbari.oni.etc.jdk.Loggers.given
import org.mbari.oni.etc.nats.{NatsPublisher, NatsSubscriber}
import org.mbari.oni.etc.sse.{SseBroadcaster, SseRoutes}
import sttp.tapir.server.vertx.VertxFutureServerInterpreter.VertxFutureToScalaFuture
import sttp.tapir.server.vertx.{VertxFutureServerInterpreter, VertxFutureServerOptions}

import scala.concurrent.Await
import scala.concurrent.duration.Duration

/**
 * Launches Oni
 */
object Main:

    def main(args: Array[String]): Unit =

        // Set the timezone to UTC to avoid timezone issues with JDBC
        System.setProperty("user.timezone", "UTC")

        val s =
            """
        |_______/\\\\\__________________________
        | _____/\\\///\\\________________________
        |  ___/\\\/__\///\\\_________________/\\\_
        |   __/\\\______\//\\\__/\\/\\\\\\___\///__
        |    _\/\\\_______\/\\\_\/\\\////\\\___/\\\_
        |     _\//\\\______/\\\__\/\\\__\//\\\_\/\\\_
        |      __\///\\\__/\\\____\/\\\___\/\\\_\/\\\_
        |       ____\///\\\\\/_____\/\\\___\/\\\_\/\\\_
        |        ______\/////_______\///____\///__\///__""".stripMargin + s"  v${AppConfig.Version}"
        println(s)

        val log  = System.getLogger(getClass.getName)
        val port = sys.env.get("HTTP_PORT").flatMap(_.toIntOption).getOrElse(8080)
        log.atInfo.log(s"Starting ${AppConfig.Name} v${AppConfig.Version} on port $port")

        // Publishes concept changes to NATS (if enabled) so downstream apps can refresh their caches
        val natsPublisher  = NatsPublisher.autowire(AppConfig.DefaultNatsConfig)
        // Learns about changes made by other Oni instances so we can clear our own caches
        val natsSubscriber = NatsSubscriber.autowire(AppConfig.DefaultNatsConfig)
        sys.addShutdownHook:
            natsSubscriber.foreach(_.close())
            natsPublisher.foreach(_.close())

        val serverOptions = VertxFutureServerOptions
            .customiseInterceptors
            .metricsInterceptor(Endpoints.prometheusMetrics.metricsInterceptor())
            .options

        val vertx             = Vertx.vertx(new VertxOptions().setWorkerPoolSize(AppConfig.NumberOfThreads))
        val httpServerOptions = new HttpServerOptions().setCompressionSupported(true)
        val server            = vertx.createHttpServer(httpServerOptions)
        val router            = Router.router(vertx)

        // Log all requests at DEBUG, and log the time taken for each request at INFO. This
        // gives us visibility into all requests and their performance without overwhelming
        // the logs with INFO-level messages.
        val debugLogger = log.atDebug // Avoid object allocation
        val infoLogger  = log.atInfo  // Avoid object allocation
        router
            .route()
            .handler(ctx =>
                val start         = System.currentTimeMillis()
                val method        = ctx.request().method()
                val path          = ctx.request().uri()
                val remoteAddress =
                    Option(ctx.request().getHeader("X-Real-IP")).getOrElse(ctx.request().remoteAddress().host())
                debugLogger.log(s"→ $method $path from $remoteAddress")
                ctx.addEndHandler(_ =>
                    val dt = System.currentTimeMillis() - start
                    infoLogger.log(s"← $method $path ${dt}ms from $remoteAddress")
                )
                ctx.next()
            )

        // Push concept changes to clients connected to the SSE endpoint (if enabled)
        val sseBroadcaster = AppConfig.DefaultSseConfig.filter(_.enable).map: config =>
            val broadcaster = SseBroadcaster(Endpoints.entityMangerFactory)
            val path        = s"/${AppConfig.DefaultHttpConfig.contextPath}/${config.path}"
            SseRoutes.register(router, broadcaster, path)
            vertx.setPeriodic(config.heartbeat.toMillis, _ => broadcaster.heartbeat())
            log.atInfo.log(s"Adding route:      GET $path (server-sent events)")
            broadcaster
        sys.addShutdownHook:
            sseBroadcaster.foreach(_.close())

        val interpreter = VertxFutureServerInterpreter(serverOptions)

        Endpoints
            .endpoints
            .foreach(endpoint =>
                interpreter
                    .blockingRoute(endpoint)
                    .apply(router)
            )

        // Add our documentation endpoints
        Endpoints
            .docEndpoints
            .foreach(endpoint =>
                interpreter
                    .route(endpoint)
                    .apply(router)
            )

        interpreter.route(Endpoints.metricsEndpoint).apply(router)

        router
            .getRoutes
            .forEach(r => log.atInfo.log(f"Adding route: ${r.methods()}%8s ${r.getPath}%s"))

        router
            .errorHandler(
                500,
                ctx =>
                    Option(ctx.failure()) match
                        case Some(_: IllegalArgumentException) =>
                            // Client sent a malformed URL (e.g. invalid percent-encoding like %uf).
                            // Log at WARN — this is a client error, not a server fault.
                            // Avoid calling ctx.request().path() here as path normalization is
                            // what threw in the first place; use uri() for the raw, unnormalized value.
                            log.atWarn
                                .withCause(ctx.failure())
                                .log(s"Bad request (malformed URL): ${ctx.request().uri()}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(400).end()
                        case Some(t)                           =>
                            log.atError.withCause(t).log(s"Unhandled exception in route: ${ctx.request().uri()}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
                        case None                              =>
                            log.atError.log(s"Error 500 in route: ${ctx.request().uri()}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
            )

        val program = server.requestHandler(router).listen(port).asScala

        Await.result(program, Duration.Inf)

