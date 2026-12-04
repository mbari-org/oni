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

import org.mbari.oni.etc.circe.CirceCodecs.{*, given}
import org.mbari.oni.jpa.{ChangeBus, ChangeEvent}
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SseBroadcasterSuite extends munit.FunSuite:

    private class CollectingClient extends SseClient:
        val frames  = new CopyOnWriteArrayList[String]()
        var closed  = false
        override def write(frame: String): Unit = frames.add(frame)
        override def close(): Unit              = closed = true

    /** Holds the broadcaster thread inside a write once gated, so the queue can be filled deliberately */
    private class GatedClient extends SseClient:
        val frames         = new CopyOnWriteArrayList[String]()
        val eventEntered   = new CountDownLatch(1)
        val releaseEvent   = new CountDownLatch(1)
        val refreshEntered = new CountDownLatch(1)
        val releaseRefresh = new CountDownLatch(1)
        override def write(frame: String): Unit =
            if frame == changeFrame(1) then
                eventEntered.countDown()
                releaseEvent.await()
            else if frame == refreshAllFrame then
                refreshEntered.countDown()
                releaseRefresh.await()
            frames.add(frame)
        override def close(): Unit = ()

    private class FailingClient extends SseClient:
        @volatile var failing                   = false
        override def write(frame: String): Unit = if failing then throw new RuntimeException("boom")
        override def close(): Unit              = ()

    private def messageOf(e: ChangeEvent): SseMessage =
        SseMessage(e.action().toString, e.dataType().toString, Option(e.id()).map(_.toString.toLong))

    private def await(deadline: FiniteDuration = 5.seconds)(cond: => Boolean): Unit =
        val until = Deadline.now + deadline
        while !cond && Deadline.now < until do Thread.sleep(20)
        assert(cond, "condition was not met before the deadline")

    private def changeFrame(conceptId: Long): String =
        "event: change\ndata: {\"action\":\"UPDATED\",\"dataType\":\"CONCEPT\",\"conceptId\":" + conceptId + "}\n\n"

    private val refreshAllFrame = "event: change\ndata: {\"action\":\"UPDATED\",\"dataType\":\"CONCEPT\"}\n\n"

    test("a published change is broadcast as an SSE frame") {
        val client      = CollectingClient()
        val broadcaster = new SseBroadcaster(messageOf)
        try
            broadcaster.addClient(client)
            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(42))
            await()(client.frames.size() == 2)
            assertEquals(client.frames.asScala.toSeq, Seq(SseBroadcaster.SyncFrame, changeFrame(42)))
        finally broadcaster.close()
    }

    test("user accounts and preference nodes are not broadcast") {
        val client      = CollectingClient()
        val broadcaster = new SseBroadcaster(messageOf)
        try
            broadcaster.addClient(client)
            ChangeBus.publish(Action.CREATED, DataType.USER_ACCOUNT, java.lang.Long.valueOf(1))
            ChangeBus.publish(Action.UPDATED, DataType.PREFERENCE_NODE, "x")
            Thread.sleep(200)
            assertEquals(client.frames.asScala.toSeq, Seq(SseBroadcaster.SyncFrame))
        finally broadcaster.close()
    }

    test("changes are not resolved or retained without connected clients") {
        val resolved    = new AtomicInteger()
        val client      = CollectingClient()
        val broadcaster = new SseBroadcaster(event =>
            resolved.incrementAndGet()
            messageOf(event)
        )
        try
            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(42))
            broadcaster.addClient(client)
            Thread.sleep(1200)
            assertEquals(resolved.get(), 0)
            assertEquals(client.frames.asScala.toSeq, Seq(SseBroadcaster.SyncFrame))
        finally broadcaster.close()
    }

    test("heartbeat sends a comment frame to every client") {
        val client      = CollectingClient()
        val broadcaster = new SseBroadcaster(messageOf)
        try
            broadcaster.addClient(client)
            broadcaster.heartbeat()
            assertEquals(client.frames.asScala.toSeq, Seq(SseBroadcaster.SyncFrame, ": ping\n\n"))
        finally broadcaster.close()
    }

    test("a client whose write fails is dropped") {
        val client      = FailingClient()
        val broadcaster = new SseBroadcaster(messageOf)
        try
            broadcaster.addClient(client)
            assertEquals(broadcaster.clientCount, 1)
            client.failing = true
            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(1))
            await()(broadcaster.clientCount == 0)
        finally broadcaster.close()
    }

    test("a client that can't take its sync event is never registered") {
        val client      = FailingClient()
        client.failing = true
        val broadcaster = new SseBroadcaster(messageOf)
        try
            broadcaster.addClient(client)
            assertEquals(broadcaster.clientCount, 0)
        finally broadcaster.close()
    }

    test("a full queue collapses its pending snapshot and preserves later events") {
        val client      = GatedClient()
        val broadcaster = new SseBroadcaster(messageOf, maxQueueSize = 2)
        try
            broadcaster.addClient(client)
            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(1))
            assert(client.eventEntered.await(5, TimeUnit.SECONDS))
            // The broadcaster is stuck writing event 1, so 2 and 3 fill the queue and 4 and 5 are dropped
            (2L to 5L).foreach(id => ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(id)))
            client.releaseEvent.countDown()
            assert(client.refreshEntered.await(5, TimeUnit.SECONDS))
            // This event is offered after the overflow snapshot was drained, so it must still be delivered.
            ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(6))
            client.releaseRefresh.countDown()
            await()(client.frames.size() == 4)
            assertEquals(
                client.frames.asScala.toSeq,
                Seq(SseBroadcaster.SyncFrame, changeFrame(1), refreshAllFrame, changeFrame(6))
            )
        finally
            client.releaseEvent.countDown()
            client.releaseRefresh.countDown()
            broadcaster.close()
    }

    test("nothing is broadcast after close") {
        val client      = CollectingClient()
        val broadcaster = new SseBroadcaster(messageOf)
        broadcaster.addClient(client)
        broadcaster.close()
        ChangeBus.publish(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(1))
        Thread.sleep(200)
        assertEquals(client.frames.asScala.toSeq, Seq(SseBroadcaster.SyncFrame))
        assert(client.closed)
    }

    test("messages round trip through JSON") {
        val msg = SseMessage("UPDATED", "MEDIA", Some(9), Some("Lophogastrida"), Some("17"))
        assertEquals(io.circe.parser.decode[SseMessage](msg.stringify), Right(msg))
        // Missing fields are omitted from the JSON
        assertEquals(
            SseMessage("DELETED", "CONCEPT").stringify,
            """{"action":"DELETED","dataType":"CONCEPT"}"""
        )
    }
