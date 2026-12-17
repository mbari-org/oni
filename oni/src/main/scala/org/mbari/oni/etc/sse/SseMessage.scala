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
 * The data of a `created`, `updated`, `deleted` or scoped `reload` server-sent event (see [[SseObservable]]): a minimal
 * description of a committed change. It tells a client that something changed so it can refresh (e.g. invalidate a
 * cache) without sending the entire record. The client queries Oni for the current state.
 *
 * @param action
 *   1 of Created, Updated, or Deleted, like annosaurus's
 * @param dataType
 *   The kind of record that changed, in UpperCamelCase like annosaurus's, e.g. Concept, ConceptName, LinkRealization
 * @param conceptId
 *   The id of the concept that owns the changed record, read when the change committed, so deletes have it too. None
 *   when there's no single owner (a bulk change, or a Reference, which many concepts share); clients should then
 *   refresh whatever of this dataType they show.
 * @param recordId
 *   The primary key of the changed record. None in a scoped `reload`, when many records changed (e.g. a bulk rename of
 *   link targets).
 */
case class SseMessage(
    action: String,
    dataType: String,
    conceptId: Option[Long] = None,
    recordId: Option[String] = None
)

object SseMessage:

    def from(event: ChangeEvent): SseMessage =
        SseMessage(
            event.action().camelCaseName,
            event.dataType().camelCaseName,
            Option(event.conceptId()).map(_.longValue()),
            Option(event.id()).map(_.toString)
        )
