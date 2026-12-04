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

import org.mbari.oni.jpa.ChangeEvent

/**
 * A minimal message describing a committed change, pushed to clients over server-sent events. It tells a client that
 * something changed so it can refresh (e.g. invalidate a cache) without sending the entire record. The client queries
 * Oni for the current state.
 *
 * @param action
 *   1 of CREATED, UPDATED, or DELETED
 * @param dataType
 *   The kind of record that changed, e.g. CONCEPT, CONCEPT_NAME, LINK_REALIZATION
 * @param conceptId
 *   The id of the concept that owns the changed record. None when it could not be resolved (e.g. a deleted record, a
 *   bulk change, or a REFERENCE, which many concepts share); clients should then refresh broadly rather than for a
 *   single concept.
 * @param conceptName
 *   The concept's primary name, when known. Names can change, so clients should key off conceptId when it's present.
 * @param recordId
 *   The primary key of the changed record. None if many records changed (e.g. a bulk rename of link targets).
 */
case class SseMessage(
    action: String,
    dataType: String,
    conceptId: Option[Long] = None,
    conceptName: Option[String] = None,
    recordId: Option[String] = None
)

object SseMessage:

    /** The SSE event type used for change messages */
    val EventType = "change"

    /** Tells clients that anything may have changed. Used when a full queue dropped events */
    val RefreshAll: SseMessage = SseMessage(ChangeEvent.Action.UPDATED.toString, ChangeEvent.DataType.CONCEPT.toString)

    def from(event: ChangeEvent, concept: Option[(Long, Option[String])]): SseMessage =
        SseMessage(
            event.action().toString,
            event.dataType().toString,
            concept.map(_._1),
            concept.flatMap(_._2),
            Option(event.id()).map(_.toString)
        )
