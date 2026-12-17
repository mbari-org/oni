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

import io.reactivex.rxjava3.subjects.PublishSubject
import org.mbari.oni.jpa.ChangeEvent
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

class NatsObservableSuite extends munit.FunSuite:

    private def selected(values: Any*): Seq[ChangeEvent] =
        val bus  = PublishSubject.create[Any]()
        val seen = new CopyOnWriteArrayList[ChangeEvent]()
        val d    = NatsObservable(bus).subscribe(e => seen.add(e))
        values.foreach(bus.onNext)
        d.dispose()
        seen.asScala.toSeq

    test("selects concept-data changes, in order") {
        val a = ChangeEvent(Action.CREATED, DataType.CONCEPT, java.lang.Long.valueOf(1))
        val b = ChangeEvent(Action.UPDATED, DataType.LINK_REALIZATION, null)
        assertEquals(selected(a, b), Seq(a, b))
    }

    test("user accounts, preference nodes and values that aren't ChangeEvents are not selected") {
        assertEquals(
            selected(
                ChangeEvent(Action.CREATED, DataType.USER_ACCOUNT, java.lang.Long.valueOf(1)),
                ChangeEvent(Action.UPDATED, DataType.PREFERENCE_NODE, "x"),
                "not a change"
            ),
            Seq.empty
        )
    }

    test("encodes a change as action, dataType and id, with no origin in the JSON") {
        val json = NatsObservable.encode(ChangeEvent(Action.CREATED, DataType.CONCEPT, java.lang.Long.valueOf(42)))
        assertEquals(json, """{"action":"Created","dataType":"Concept","id":"42"}""")
    }

    test("a missing id is omitted from the JSON") {
        assertEquals(
            NatsObservable.encode(ChangeEvent(Action.UPDATED, DataType.MEDIA, null)),
            """{"action":"Updated","dataType":"Media"}"""
        )
    }

    test("decodes what it encodes; ids come back as strings") {
        val json = NatsObservable.encode(ChangeEvent(Action.DELETED, DataType.CONCEPT_NAME, java.lang.Long.valueOf(7)))
        assertEquals(NatsObservable.decode(json), Some(ChangeEvent(Action.DELETED, DataType.CONCEPT_NAME, "7")))
    }

    test("an unknown action or data type decodes as a generic concept change") {
        assertEquals(
            NatsObservable.decode("""{"action":"TRUNCATED","dataType":"SOMETHING_NEW","id":"5"}"""),
            Some(ChangeEvent(Action.UPDATED, DataType.CONCEPT, "5"))
        )
    }

    test("a message from an older oni, with a source field, still decodes") {
        assertEquals(
            NatsObservable.decode("""{"action":"UPDATED","dataType":"MEDIA","id":"3","source":"some-instance"}"""),
            Some(ChangeEvent(Action.UPDATED, DataType.MEDIA, "3"))
        )
    }

    test("a data type spelled as the constant's name, as an older oni sends, still decodes") {
        for t <- DataType.values() do
            assertEquals(
                NatsObservable.decode(s"""{"action":"Updated","dataType":"${t.name}","id":"1"}""").map(_.dataType()),
                Some(t)
            )
    }

    test("every data type decodes from its UpperCamelCase name") {
        for t <- DataType.values() do
            assertEquals(
                NatsObservable.decode(s"""{"action":"Updated","dataType":"${t.camelCaseName}","id":"1"}""").map(_.dataType()),
                Some(t)
            )
    }

    test("an action spelled either way decodes: UpperCamelCase, or the constant's name as an older oni sends") {
        for a <- Action.values(); name <- Seq(a.camelCaseName, a.name) do
            assertEquals(
                NatsObservable.decode(s"""{"action":"$name","dataType":"Media","id":"1"}""").map(_.action()),
                Some(a),
                name
            )
    }

    test("anything else is not a message") {
        assertEquals(NatsObservable.decode("this is not json"), None)
        assertEquals(NatsObservable.decode("""{"uuid":"abc"}"""), None)
    }

    test("reloadAll is a concept change with no id") {
        assertEquals(NatsObservable.reloadAll, ChangeEvent(Action.UPDATED, DataType.CONCEPT, null))
    }

    test("carries the owning concept, so other instances' events have it too") {
        val event = ChangeEvent(Action.DELETED, DataType.MEDIA, java.lang.Long.valueOf(7), java.lang.Long.valueOf(42))
        val json  = NatsObservable.encode(event)
        assertEquals(json, """{"action":"Deleted","dataType":"Media","id":"7","conceptId":42}""")
        assertEquals(
            NatsObservable.decode(json),
            Some(ChangeEvent(Action.DELETED, DataType.MEDIA, "7", java.lang.Long.valueOf(42)))
        )
    }

    test("a message without a conceptId, as an older oni sends, has no owning concept") {
        assertEquals(NatsObservable.decode("""{"action":"Updated","dataType":"Media","id":"3"}""").map(_.conceptId()), Some(null))
    }
