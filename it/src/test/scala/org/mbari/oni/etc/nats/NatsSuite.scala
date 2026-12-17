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

import io.nats.client.impl.Headers
import io.nats.client.{Message as JMessage, Nats as JNats}
import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}
import org.mbari.oni.etc.rxjava.EventBus
import org.mbari.oni.jpa.ChangeEvent
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

/**
 * Publishes and receives through a real NATS server running in a container. A raw NATS client watches the topic and
 * plays the part of other Oni instances.
 */
class NatsSuite extends munit.FunSuite:

    private val container = new GenericContainer(DockerImageName.parse("nats:latest"))
    container.addExposedPort(4222)
    container.start()
    Runtime.getRuntime.addShutdownHook(new Thread(() => container.stop()))

    private val natsUrl = s"nats://localhost:${container.getMappedPort(4222)}"
    private val topic   = "test.oni"
    private val config  = NatsConfig(natsUrl, enable = true, topic = topic)

    // Private subjects, so these tests don't interact with the global EventBus
    private val source: Subject[Any] = PublishSubject.create[Any]().toSerialized
    private val remote: Subject[Any] = PublishSubject.create[Any]().toSerialized
    private val remoteReceived       = new LinkedBlockingQueue[ChangeEvent]()
    remote.ofType(classOf[ChangeEvent]).subscribe(e => remoteReceived.offer(e))

    private val nats = Nats.autowire(Some(config), source, remote).getOrElse(fail("Nats.autowire returned None"))

    // Everything on the topic, with headers
    private val nc       = JNats.connect(natsUrl)
    private val received = new LinkedBlockingQueue[JMessage]()
    nc.createDispatcher(msg => received.offer(msg)).subscribe(topic)
    nc.flush(Duration.ofSeconds(2))

    assert(nats.awaitReady(Duration.ofSeconds(10)), "Nats never subscribed")

    override def afterAll(): Unit =
        nats.close()
        nc.close()

    override def beforeEach(context: BeforeEach): Unit =
        awaitQuiet()
        received.clear()
        remoteReceived.clear()

    /** Waits until nothing new has arrived for a while, so one test's messages don't leak into the next */
    private def awaitQuiet(): Unit =
        var last = -1
        while received.size() + remoteReceived.size() != last do
            last = received.size() + remoteReceived.size()
            Thread.sleep(300)

    private def pollPublished(timeoutMs: Long = 5000): Option[JMessage] =
        Option(received.poll(timeoutMs, TimeUnit.MILLISECONDS))

    private def json(msg: JMessage): String = new String(msg.getData, StandardCharsets.UTF_8)

    private def pollRemote(timeoutMs: Long = 5000): Option[ChangeEvent] =
        Option(remoteReceived.poll(timeoutMs, TimeUnit.MILLISECONDS))

    /** Publishes to the topic as another Oni instance would */
    private def publishAsOtherInstance(json: String, origin: Option[String] = Some(UUID.randomUUID().toString)): Unit =
        val data = json.getBytes(StandardCharsets.UTF_8)
        origin match
            case Some(o) => nc.publish(topic, new Headers().put(NatsObservable.originHeader, o), data)
            case None    => nc.publish(topic, data)
        nc.flush(Duration.ofSeconds(2))

    // --- publishing

    test("publishes this instance's changes as JSON, tagged with its origin header") {
        source.onNext(ChangeEvent(Action.UPDATED, DataType.CONCEPT, java.lang.Long.valueOf(99)))
        val msg = pollPublished().getOrElse(fail("Nothing was published"))
        assertEquals(json(msg), """{"action":"UPDATED","dataType":"CONCEPT","id":"99"}""")
        assertEquals(msg.getHeaders.getFirst(NatsObservable.originHeader), nats.instanceId)
    }

    test("publishes a change with no id") {
        source.onNext(ChangeEvent(Action.UPDATED, DataType.LINK_TEMPLATE, null))
        assertEquals(pollPublished().map(json), Some("""{"action":"UPDATED","dataType":"LINK_TEMPLATE"}"""))
    }

    test("does not publish user account or preference changes") {
        source.onNext(ChangeEvent(Action.CREATED, DataType.USER_ACCOUNT, java.lang.Long.valueOf(1)))
        source.onNext(ChangeEvent(Action.UPDATED, DataType.PREFERENCE_NODE, "x"))
        assertEquals(pollPublished(1000), None)
    }

    test("publishes identical changes queued together once") {
        (1 to 20).foreach(_ => source.onNext(ChangeEvent(Action.UPDATED, DataType.CONCEPT_NAME, java.lang.Long.valueOf(5))))
        Thread.sleep(500)
        assert(received.size() >= 1 && received.size() < 20, s"Expected coalescing but received ${received.size()}")
    }

    test("does not report its own messages as remote") {
        source.onNext(ChangeEvent(Action.CREATED, DataType.MEDIA, java.lang.Long.valueOf(3)))
        assert(pollPublished().isDefined, "The change should still be published")
        assertEquals(pollRemote(1000), None)
    }

    // --- receiving

    test("reports changes published by other instances as remote") {
        publishAsOtherInstance("""{"action":"DELETED","dataType":"CONCEPT_NAME","id":"12"}""")
        assertEquals(pollRemote(), Some(ChangeEvent(Action.DELETED, DataType.CONCEPT_NAME, "12")))
    }

    test("a message with no origin header, as an older oni sends, is remote") {
        publishAsOtherInstance("""{"action":"UPDATED","dataType":"MEDIA","id":"9","source":"old"}""", origin = None)
        assertEquals(pollRemote(), Some(ChangeEvent(Action.UPDATED, DataType.MEDIA, "9")))
    }

    test("ignores a message carrying this instance's origin") {
        publishAsOtherInstance("""{"action":"UPDATED","dataType":"CONCEPT","id":"1"}""", origin = Some(nats.instanceId))
        assertEquals(pollRemote(1000), None)
    }

    test("an unknown action or data type is reported as a generic concept change") {
        publishAsOtherInstance("""{"action":"TRUNCATED","dataType":"SOMETHING_NEW","id":"5"}""")
        assertEquals(pollRemote(), Some(ChangeEvent(Action.UPDATED, DataType.CONCEPT, "5")))
    }

    test("an unparseable message is ignored and the subscription keeps working") {
        publishAsOtherInstance("this is not json")
        publishAsOtherInstance("""{"action":"CREATED","dataType":"MEDIA","id":"8"}""")
        assertEquals(pollRemote(), Some(ChangeEvent(Action.CREATED, DataType.MEDIA, "8")))
    }

    test("remote changes are not echoed back to NATS") {
        publishAsOtherInstance("""{"action":"UPDATED","dataType":"CONCEPT","id":"3"}""")
        assert(pollRemote().isDefined)
        Thread.sleep(1500) // generous time for a (wrong) echo to arrive
        assertEquals(received.size(), 1, "Only the original message should be on the topic")
    }

    // --- reloads

    test("emits a reload when it first subscribes, since anything published before then was missed") {
        val remote2   = PublishSubject.create[Any]().toSerialized
        val reloads   = new LinkedBlockingQueue[Any]()
        remote2.subscribe(m => reloads.offer(m))
        val another   = Nats.autowire(Some(config), PublishSubject.create[Any](), remote2).get
        try assertEquals(Option(reloads.poll(10, TimeUnit.SECONDS)), Some(NatsObservable.reloadAll))
        finally another.close()
    }

    test("emits a reload after jnats reconnects and resubscribes, and keeps receiving") {
        nats.forceReconnect()
        assertEquals(pollRemote(10000), Some(NatsObservable.reloadAll))
        publishAsOtherInstance("""{"action":"UPDATED","dataType":"MEDIA","id":"77"}""")
        assertEquals(pollRemote(), Some(ChangeEvent(Action.UPDATED, DataType.MEDIA, "77")))
    }

    test("keeps publishing after jnats reconnects") {
        nats.forceReconnect()
        assertEquals(pollRemote(10000), Some(NatsObservable.reloadAll))
        source.onNext(ChangeEvent(Action.DELETED, DataType.CONCEPT, java.lang.Long.valueOf(55)))
        assertEquals(pollPublished().map(json), Some("""{"action":"DELETED","dataType":"CONCEPT","id":"55"}"""))
    }

    // --- lifecycle

    test("closing does not complete the remote subject, which may be shared") {
        val shared  = PublishSubject.create[Any]()
        val another = Nats.autowire(Some(config), PublishSubject.create[Any](), shared).get
        another.close()
        assert(!shared.hasComplete, "The remote subject was completed")
    }

    test("autowire returns None when NATS is disabled or unconfigured") {
        assert(Nats.autowire(None).isEmpty)
        assert(Nats.autowire(Some(config.copy(enable = false))).isEmpty)
    }

    test("autowire defaults to the global EventBus") {
        val another = Nats.autowire(Some(config)).get
        try
            assert(another.awaitReady(Duration.ofSeconds(10)))
            received.clear()
            EventBus.RxSubject.onNext(ChangeEvent(Action.UPDATED, DataType.MEDIA, java.lang.Long.valueOf(-31)))
            val msg = pollPublished().getOrElse(fail("Nothing was published from the global EventBus"))
            assertEquals(msg.getHeaders.getFirst(NatsObservable.originHeader), another.instanceId)
        finally another.close()
    }
