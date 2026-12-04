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

package org.mbari.oni.etc.sse

import io.vertx.core.Vertx
import io.vertx.core.http.{HttpClientOptions, HttpMethod, HttpServerOptions}
import io.vertx.ext.web.Router
import org.mbari.oni.jpa.ChangeBus
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}

import scala.concurrent.duration.*

class SseRoutesSuite extends munit.FunSuite:

    private def await(deadline: FiniteDuration = 5.seconds)(cond: => Boolean): Unit =
        val until = Deadline.now + deadline
        while !cond && Deadline.now < until do Thread.sleep(20)
        assert(cond, "condition was not met before the deadline")

    test("GET sends a sync event, then streams change events as SSE frames") {
        val vertx       = Vertx.vertx()
        val broadcaster = new SseBroadcaster(e => SseMessage(e.action().toString, e.dataType().toString))
        try
            val router = Router.router(vertx)
            SseRoutes.register(router, broadcaster, "/v1/events")
            val server = vertx
                .createHttpServer(new HttpServerOptions().setCompressionSupported(true))
                .requestHandler(router)
                .listen(0)
                .toCompletionStage
                .toCompletableFuture
                .join()

            val httpClient = vertx.createHttpClient(new HttpClientOptions().setDecompressionSupported(false))
            val received   = new StringBuilder
            val request    = httpClient
                .request(HttpMethod.GET, server.actualPort(), "localhost", "/v1/events")
                .toCompletionStage
                .toCompletableFuture
                .join()
            request.putHeader("Accept-Encoding", "gzip")
            // Set the body handler in the callback that receives the response, so no frame that arrives early is lost
            val response   = request
                .send()
                .onSuccess(r => r.handler(buf => received.synchronized(received.append(buf.toString))))
                .toCompletionStage
                .toCompletableFuture
                .join()

            assertEquals(response.statusCode(), 200)
            assertEquals(response.getHeader("Content-Type"), "text/event-stream")
            assert(!Option(response.getHeader("Content-Encoding")).exists(_.toLowerCase.contains("gzip")))
            await()(received.synchronized(received.toString).contains(SseBroadcaster.SyncFrame))

            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(7))
            await()(
                received
                    .synchronized(received.toString)
                    .contains("event: change\ndata: {\"action\":\"UPDATED\",\"dataType\":\"CONCEPT\"}\n\n")
            )

            broadcaster.heartbeat()
            await()(received.synchronized(received.toString).contains(": ping\n\n"))

            httpClient.close().toCompletionStage.toCompletableFuture.join()
            await()(broadcaster.clientCount == 0)
        finally
            broadcaster.close()
            vertx.close().toCompletionStage.toCompletableFuture.join()
    }
