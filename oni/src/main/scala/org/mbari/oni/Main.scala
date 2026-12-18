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
import org.mbari.oni.etc.jwt.{JwtAuthHandler, JwtService}
import org.mbari.oni.etc.nats.Nats
import org.mbari.oni.etc.rxjava.EventBus
import org.mbari.oni.etc.sse.SSE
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

        // Publishes this instance's concept changes to NATS (if enabled), and puts other instances' changes on
        // EventBus.RemoteRxSubject so our caches and SSE clients hear about them too
        val nats = Nats.autowire(AppConfig.DefaultNatsConfig)
        sys.addShutdownHook:
            nats.foreach(_.close())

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
                // Redacted: SSE clients may pass their JWT as ?token=
                val path          = JwtAuthHandler.redact(ctx.request().uri())
                val remoteAddress =
                    Option(ctx.request().getHeader("X-Real-IP")).getOrElse(ctx.request().remoteAddress().host())
                debugLogger.log(s"→ $method $path from $remoteAddress")
                ctx.addEndHandler(_ =>
                    val dt = System.currentTimeMillis() - start
                    infoLogger.log(s"← $method $path ${dt}ms from $remoteAddress")
                )
                ctx.next()
            )

        // Push concept changes, local and from other instances, to clients connected to the SSE endpoint (if enabled).
        // A plain Vert.x route because the Future-based Tapir interpreter can't stream. Tapir's secureEndpoint doesn't
        // apply here, so JwtAuthHandler enforces the same bearer token before the stream opens. Browser EventSource
        // can't set headers, so ?token=<jwt> is also accepted here; every URI we log is redacted.
        SSE.autowire(AppConfig.DefaultSseConfig, EventBus.AllChanges)
            .foreach: sse =>
                val path = s"/${AppConfig.DefaultHttpConfig.contextPath}/events"
                router
                    .get(path)
                    .handler(JwtAuthHandler(summon[JwtService](using Endpoints.given_JwtService), allowQueryToken = true))
                    .handler(sse)
                log.atInfo.log(s"Adding route:      GET $path (server-sent events)")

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
                                .log(s"Bad request (malformed URL): ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(400).end()
                        case Some(t)                           =>
                            log.atError.withCause(t).log(s"Unhandled exception in route: ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
                        case None                              =>
                            log.atError.log(s"Error 500 in route: ${JwtAuthHandler.redact(ctx.request().uri())}")
                            if !ctx.response().ended() then ctx.response().setStatusCode(500).end()
            )

        val program = server.requestHandler(router).listen(port).asScala

        Await.result(program, Duration.Inf)

