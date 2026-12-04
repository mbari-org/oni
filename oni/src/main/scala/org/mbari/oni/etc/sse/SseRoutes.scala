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

import io.vertx.core.http.HttpServerResponse
import io.vertx.ext.web.Router
import org.mbari.oni.etc.jdk.Loggers.given

/**
 * The SSE endpoint, registered directly on the Vert.x router rather than through tapir: an SSE response stays open for
 * the life of the connection, which doesn't fit tapir's request/response model.
 */
object SseRoutes:

    private val log = System.getLogger(getClass.getName)

    /**
     * Registers `GET <path>` as a server-sent events stream from the broadcaster. The path should include the
     * server's context path, e.g. "/v1/events". Clients should open the stream before their first fetch, then refresh
     * on every `sync` and `change` event. A `change` without a conceptId means refresh everything.
     */
    def register(router: Router, broadcaster: SseBroadcaster, path: String): Unit =
        router
            .get(path)
            .handler(ctx =>
                val response = ctx.response()
                response.putHeader("Content-Type", "text/event-stream")
                // Vert.x treats this as an opt-out from the server's global compression setting
                response.putHeader("Content-Encoding", "identity")
                response.putHeader("Cache-Control", "no-cache")
                // Tell nginx and similar proxies not to buffer the stream
                response.putHeader("X-Accel-Buffering", "no")
                response.setChunked(true)
                val client = VertxSseClient(response)
                response.closeHandler(_ => broadcaster.removeClient(client))
                // How long the client should wait before reconnecting if the connection drops
                client.write("retry: 3000\n\n")
                broadcaster.addClient(client)
                log.atDebug.log(s"SSE client connected: ${ctx.request().remoteAddress()}")
            )

    private class VertxSseClient(response: HttpServerResponse) extends SseClient:

        override def write(frame: String): Unit =
            // A full write queue means the client isn't reading. Failing the write makes the broadcaster drop it;
            // the client reconnects and gets a sync event
            if response.writeQueueFull() then
                response.reset()
                throw new IllegalStateException("SSE client is not reading fast enough")
            else response.write(frame)

        override def close(): Unit = response.end()
