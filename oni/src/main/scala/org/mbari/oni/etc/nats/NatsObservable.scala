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

import io.reactivex.rxjava3.core.Observable
import org.mbari.oni.etc.circe.CirceCodecs.{*, given}
import org.mbari.oni.jpa.ChangeEvent
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}

/**
 * Converts between the EventBus and the JSON messages carried on oni's NATS topic. The oni-specific half of [[Nats]].
 */
object NatsObservable extends NatsProtocol[ChangeEvent]:

    /**
     * Selects the changes to publish: concept data only, so user accounts and preferences never leave the instance.
     *
     * @param source
     *   this instance's changes, typically EventBus.RxSubject
     */
    def apply(source: Observable[?]): Observable[ChangeEvent] =
        source.ofType(classOf[ChangeEvent]).filter(_.affectsConceptData())

    override val originHeader: String = "Oni-Origin"

    override def encode(message: ChangeEvent): String = NatsMessage.from(message).stringify

    override def decode(json: String): Option[ChangeEvent] = json.reify[NatsMessage].toOption.map(_.toChangeEvent)

    /** A concept change with no id: the cache clears, and SSE clients refresh everything */
    override val reloadAll: ChangeEvent = ChangeEvent(Action.UPDATED, DataType.CONCEPT, null)
