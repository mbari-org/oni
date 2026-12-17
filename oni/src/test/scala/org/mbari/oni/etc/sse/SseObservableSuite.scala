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

import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.oni.etc.circe.CirceCodecs.{*, given}
import org.mbari.oni.etc.nats.NatsObservable
import org.mbari.oni.etc.sse.SseObservable.ServerSentEvent
import org.mbari.oni.jpa.ChangeEvent
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}

import scala.jdk.CollectionConverters.*

class SseObservableSuite extends munit.FunSuite:

    private val Reload = "event: reload\ndata: {}\n\n"

    private def eventsFor(values: Any*): List[String] =
        val subject  = PublishSubject.create[Any]()
        val observer = SseObservable(subject).test()
        values.foreach(subject.onNext)
        subject.onComplete()
        observer.assertComplete()
        observer.values().asScala.map(_.value).toList

    private def dataOf(event: String): String =
        val lines = event.stripSuffix("\n\n").split("\n").toList
        // A newline inside the JSON would split it across SSE lines and corrupt the event
        assertEquals(lines.size, 2, event)
        lines(1).stripPrefix("data: ")

    test("ServerSentEvent wraps and unwraps a string"):
        assertEquals(ServerSentEvent("event: x\ndata: y\n\n").value, "event: x\ndata: y\n\n")

    test("dataType is sent in UpperCamelCase, like annosaurus's"):
        val expected = Map(
            DataType.CONCEPT          -> "Concept",
            DataType.CONCEPT_METADATA -> "ConceptMetadata",
            DataType.CONCEPT_NAME     -> "ConceptName",
            DataType.HISTORY          -> "History",
            DataType.LINK_REALIZATION -> "LinkRealization",
            DataType.LINK_TEMPLATE    -> "LinkTemplate",
            DataType.MEDIA            -> "Media",
            DataType.PREFERENCE_NODE  -> "PreferenceNode",
            DataType.REFERENCE        -> "Reference",
            DataType.USER_ACCOUNT     -> "UserAccount"
        )
        assertEquals(DataType.values().map(t => t -> t.camelCaseName).toMap, expected)

    test("action is sent in UpperCamelCase, like annosaurus's"):
        assertEquals(Action.values().map(_.camelCaseName).toList, List("Created", "Updated", "Deleted"))

    test("formats a change to one record as a named event with an SseMessage as data"):
        val e = ChangeEvent(Action.CREATED, DataType.CONCEPT_NAME, 7L, 42L)
        assertEquals(
            eventsFor(e),
            List("event: created\ndata: {\"action\":\"Created\",\"dataType\":\"ConceptName\",\"conceptId\":42,\"recordId\":\"7\"}\n\n")
        )

    test("uses the lower-cased action as the event name"):
        val names = eventsFor(Action.values.toList.map(a => ChangeEvent(a, DataType.MEDIA, 1L, 2L))*)
            .map(_.linesIterator.next())
        assertEquals(names, List("event: created", "event: updated", "event: deleted"))

    test("formats every data type that affects concept data"):
        val changes = DataType.values.toList.map(d => ChangeEvent(Action.UPDATED, d, 1L, 2L))
        val sent    = changes.filter(_.affectsConceptData())
        val events  = eventsFor(changes*)
        assertEquals(events.size, sent.size)
        sent.zip(events).foreach((c, e) => assertEquals(e, s"event: updated\ndata: ${SseMessage.from(c).stringify}\n\n"))

    test("does not send changes to user accounts or preference nodes"):
        val events = eventsFor(
            ChangeEvent(Action.UPDATED, DataType.USER_ACCOUNT, 1L),
            ChangeEvent(Action.DELETED, DataType.PREFERENCE_NODE, 2L),
            ChangeEvent(Action.UPDATED, DataType.USER_ACCOUNT, null)
        )
        assertEquals(events, Nil)

    test("data is a single line of JSON that decodes back to the message"):
        val e = ChangeEvent(Action.DELETED, DataType.LINK_REALIZATION, 99L, 5L)
        assertEquals(dataOf(eventsFor(e).head).reify[SseMessage], Right(SseMessage("Deleted", "LinkRealization", Some(5L), Some("99"))))

    test("leaves conceptId out when the owner isn't known (a REFERENCE)"):
        val e = ChangeEvent(Action.UPDATED, DataType.REFERENCE, 3L)
        assertEquals(eventsFor(e), List("event: updated\ndata: {\"action\":\"Updated\",\"dataType\":\"Reference\",\"recordId\":\"3\"}\n\n"))

    test("a concept change with no id (cache clear, NATS reconnect) becomes reload with empty data"):
        assertEquals(eventsFor(ChangeEvent(Action.UPDATED, DataType.CONCEPT, null)), List(Reload))
        assertEquals(eventsFor(NatsObservable.reloadAll), List(Reload))
        assertEquals(SseObservable.ReloadAll.value, Reload)

    test("a bulk change to another type becomes a reload scoped by action and dataType"):
        val e = ChangeEvent(Action.UPDATED, DataType.LINK_REALIZATION, null)
        assertEquals(eventsFor(e), List("event: reload\ndata: {\"action\":\"Updated\",\"dataType\":\"LinkRealization\"}\n\n"))

    test("ignores values that are not ChangeEvents"):
        val e = ChangeEvent(Action.CREATED, DataType.CONCEPT, 1L, 1L)
        assertEquals(eventsFor("a string", 42, Some(e), e).size, 1)

    test("keeps the publication order"):
        val names = eventsFor(
            ChangeEvent(Action.CREATED, DataType.CONCEPT, 1L, 1L),
            ChangeEvent(Action.UPDATED, DataType.LINK_TEMPLATE, null),
            ChangeEvent(Action.DELETED, DataType.CONCEPT_NAME, 2L, 1L),
            ChangeEvent(Action.UPDATED, DataType.CONCEPT, null)
        ).map(_.linesIterator.next())
        assertEquals(names, List("event: created", "event: reload", "event: deleted", "event: reload"))

    test("emits nothing when the source emits nothing"):
        assertEquals(eventsFor(), Nil)

    test("SseMessage takes the owning concept and record id from the change"):
        assertEquals(
            SseMessage.from(ChangeEvent(Action.DELETED, DataType.MEDIA, 12L, 34L)),
            SseMessage("Deleted", "Media", Some(34L), Some("12"))
        )
        assertEquals(
            SseMessage.from(ChangeEvent(Action.UPDATED, DataType.LINK_TEMPLATE, null)),
            SseMessage("Updated", "LinkTemplate", None, None)
        )
