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

import io.reactivex.rxjava3.core.Observable
import org.mbari.oni.etc.circe.CirceCodecs.{*, given}
import org.mbari.oni.jpa.ChangeEvent

import java.util.Optional

/**
 * Formats changes as server-sent events. The general part (ServerSentEvent, the frame format, `reload`) is shared with
 * annosaurus (org.mbari.annosaurus.etc.sse): keep it alike. Only [[apply]] is oni's.
 */
object SseObservable {

    // SSE's are just strings, but we want to distinguish them from other strings in the type system.
    // This is an opaque type, so it will be erased to String at runtime, but the compiler will treat it as a distinct type.
    opaque type ServerSentEvent = String

    object ServerSentEvent:
        def apply(event: String): ServerSentEvent = event
        extension (e: ServerSentEvent)
            def value: String = e

    /** SSE event name for a change to many records. Clients should reload the data the message describes. */
    val ReloadEvent: String = "reload"

    /**
     * Formats ChangeEvents for the wire. User accounts and preferences are dropped (see
     * ChangeEvent.affectsConceptData), as is anything that isn't a ChangeEvent. A single subscription is used so that
     * events keep the order in which they were published.
     *
     *   - A change to one record becomes an event named after its action (`created`, `updated`, `deleted`) whose data
     *     is an [[SseMessage]]: `action`, `dataType`, `recordId`, and the owning `conceptId` when there is one.
     *   - A change with no record id is a bulk change. For CONCEPT that means anything may have changed (a cache clear,
     *     or a NATS reconnect), so it becomes [[ReloadAll]]. For other types (e.g. renaming every link that points at a
     *     concept) it becomes a `reload` scoped by `action` and `dataType`.
     */
    def apply(source: Observable[?]): Observable[ServerSentEvent] =
        source.mapOptional[ServerSentEvent] {
            case e: ChangeEvent if !e.affectsConceptData() => Optional.empty()
            case e: ChangeEvent if e.id() == null          =>
                if e.dataType() == ChangeEvent.DataType.CONCEPT then Optional.of(ReloadAll)
                else Optional.of(format(ReloadEvent, SseMessage.from(e).stringify))
            case e: ChangeEvent                            =>
                Optional.of(format(e.action().toString.toLowerCase(), SseMessage.from(e).stringify))
            case _                                         => Optional.empty()
        }

    private def format(event: String, json: String): ServerSentEvent =
        ServerSentEvent(s"event: $event\ndata: $json\n\n")

    /**
     * A `reload` with no scope: anything may have changed, so clients reload everything. Sent when events were lost,
     * e.g. because the [[SseBroadcaster]] queue overflowed. Declared after `format`, which it uses.
     */
    val ReloadAll: ServerSentEvent = format(ReloadEvent, "{}")

}
