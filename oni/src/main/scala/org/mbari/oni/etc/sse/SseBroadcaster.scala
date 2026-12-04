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

import jakarta.persistence.EntityManagerFactory
import org.mbari.oni.etc.circe.CirceCodecs.{*, given}
import org.mbari.oni.etc.jdk.Loggers.given
import org.mbari.oni.jpa.{ChangeBus, ChangeEvent}

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{CopyOnWriteArrayList, LinkedBlockingQueue, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** A connected server-sent events client */
trait SseClient:

    /**
     * Write one SSE frame (e.g. "event: change\ndata: {...}\n\n") to the client. Throws if the client can't take it, and
     * the broadcaster then drops it
     */
    def write(frame: String): Unit

    /** Close the connection */
    def close(): Unit

/**
 * Pushes SseMessages to connected SSE clients. ChangeEvents from the ChangeBus (both local commits and changes learned
 * from other Oni instances) are queued and sent from a daemon thread so that a slow client never blocks the thread
 * that committed a database transaction. Changes to user accounts and preference nodes are not sent; clients only care
 * about concept data (see ChangeEvent.affectsConceptData).
 *
 * Messages only signal that something changed, and clients re-query Oni. When the queue overflows, one
 * refresh-everything message covers events that did not fit and entries drained from the pending queue before it is
 * sent. Entries left in the queue are delivered afterward. Changes made while a client was disconnected are not
 * replayed, so each client gets a sync event when it is added.
 *
 * @param toMessage
 *   Builds the message to send for a change, typically resolving the owning concept
 * @param maxQueueSize
 *   Bounds the queue of unsent messages
 */
class SseBroadcaster(toMessage: ChangeEvent => SseMessage, maxQueueSize: Int = SseBroadcaster.MaxQueueSize)
    extends AutoCloseable:

    private val log                                     = System.getLogger(getClass.getName)
    private val queue                                   = new LinkedBlockingQueue[ChangeEvent](maxQueueSize)
    private val clients                                 = new CopyOnWriteArrayList[SseClient]()
    private val dropped                                 = new AtomicLong(0)
    @volatile private var ok                            = true
    private val unsubscribe: Runnable                   = ChangeBus.subscribe(offer)

    private val thread = new Thread(() => run(), "SseBroadcaster")
    thread.setDaemon(true)
    thread.start()

    /**
     * Registers the client, then sends it a sync event. Registering first means any change committed after the sync is
     * delivered to the client, so a refresh made after the sync can't miss it.
     */
    def addClient(client: SseClient): Unit =
        clients.add(client)
        writeTo(client, SseBroadcaster.SyncFrame)

    def removeClient(client: SseClient): Unit = clients.remove(client)

    def clientCount: Int = clients.size()

    /** Queue a change for broadcasting. Never blocks. */
    def offer(event: ChangeEvent): Unit =
        if event.affectsConceptData() && !clients.isEmpty && !queue.offer(event) then dropped.incrementAndGet()

    /** Send a comment frame to every client to keep idle connections alive */
    def heartbeat(): Unit = broadcast(": ping\n\n")

    private def run(): Unit =
        while ok do
            try
                reportDropped()
                val first = queue.poll(1, TimeUnit.SECONDS)
                if first != null then
                    val pending = new java.util.ArrayList[ChangeEvent]()
                    pending.add(first)
                    queue.drainTo(pending)
                    // Coalesce duplicates that arrived together, e.g. many rows changed by a single commit
                    pending.asScala.distinct.foreach: event =>
                        if !clients.isEmpty then broadcast(frame(toMessage(event)))
            catch
                case _: InterruptedException => ok = false
                case NonFatal(e)             => log.atWarn.withCause(e).log("Unexpected error in SseBroadcaster thread")

    /** Replaces dropped events and the pending queue snapshot with one refresh-everything message */
    private def reportDropped(): Unit =
        val lost = dropped.getAndSet(0)
        if lost > 0 then
            val pending = new java.util.ArrayList[ChangeEvent]()
            queue.drainTo(pending)
            log.atWarn.log(
                s"SSE queue is full: dropped $lost events and coalesced ${pending.size()} queued events. " +
                    "Telling clients to refresh everything"
            )
            broadcast(frame(SseMessage.RefreshAll))

    private def frame(msg: SseMessage): String = s"event: ${SseMessage.EventType}\ndata: ${msg.stringify}\n\n"

    private def broadcast(frame: String): Unit =
        clients.forEach: client =>
            writeTo(client, frame)

    private def writeTo(client: SseClient, frame: String): Unit =
        try client.write(frame)
        catch
            case NonFatal(e) =>
                log.atDebug.withCause(e).log("Failed to write to SSE client, dropping it")
                clients.remove(client)

    override def close(): Unit =
        ok = false
        unsubscribe.run()
        thread.interrupt()
        clients.forEach(client => scala.util.Try(client.close()))
        clients.clear()

object SseBroadcaster:

    val MaxQueueSize = 1000

    /**
     * Sent to a client when it's added, so it refreshes what it shows. Nothing is replayed. The data line is required,
     * or EventSource won't dispatch the event.
     */
    val SyncFrame: String = "event: sync\ndata: {}\n\n"

    /**
     * Creates a SseBroadcaster whose messages name the owning concept, resolved with the given entity manager factory.
     */
    def apply(entityManagerFactory: EntityManagerFactory): SseBroadcaster =
        val resolver = ConceptChangeResolver(entityManagerFactory)
        new SseBroadcaster(event => SseMessage.from(event, resolver.resolve(event.dataType(), event.id())))
