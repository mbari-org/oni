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

package org.mbari.oni.etc.nats

import org.mbari.oni.jpa.ChangeEvent
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}


/**
 * A minimal message describing a committed change. It is used to tell other services that something changed so they can
 * refresh (e.g. invalidate a cache) without sending the entire record. The receiving service queries Oni for the
 * current state. The instance that sent it is in the `Oni-Origin` header, not in the message.
 *
 * @param action
 *   1 of Created, Updated, or Deleted. Older Oni instances send CREATED, UPDATED or DELETED, which is still accepted.
 * @param dataType
 *   The kind of record that changed, in UpperCamelCase, e.g. Concept, ConceptName, LinkRealization. Older Oni
 *   instances send the constant's name instead (e.g. CONCEPT_NAME), which is still accepted.
 * @param id
 *   The primary key of the changed record. None if many records changed (e.g. a bulk rename of link targets).
 * @param conceptId
 *   The concept that owns the record. None if there's no single owner, e.g. a reference or a bulk change.
 */
case class NatsMessage(
    action: String,
    dataType: String,
    id: Option[String] = None,
    conceptId: Option[Long] = None
):

    /**
     * An unrecognized action or type (e.g. from a newer Oni) becomes a generic concept change. Clearing too much is
     * safe. Missing a change is not.
     */
    def toChangeEvent: ChangeEvent =
        ChangeEvent(
            Action.fromName(action).orElse(Action.UPDATED),
            DataType.fromName(dataType).orElse(DataType.CONCEPT),
            id.orNull,
            conceptId.map(java.lang.Long.valueOf).orNull
        )

object NatsMessage:

    def from(event: ChangeEvent): NatsMessage =
        NatsMessage(
            event.action().camelCaseName,
            event.dataType().camelCaseName,
            Option(event.id()).map(_.toString),
            Option(event.conceptId()).map(_.longValue())
        )
