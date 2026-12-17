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

package org.mbari.oni.etc.rxjava

import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.subjects.{PublishSubject, Subject}

import java.lang.System.Logger.Level

/**
 * A message bus backed by a serialized RxJava subject. Adapted from annosaurus's EventBus; keep the two alike.
 *
 * Subscribers run on the publishing thread, and a subscriber that throws is disposed by RxJava and gets nothing more.
 * So subscribers must catch their own errors, and nothing may call onError or onComplete on a shared subject.
 */
class EventBus[T]:

    private val log = System.getLogger(getClass.getName)

    lazy val rxSubject: Subject[T] = {
        val rx = PublishSubject.create[T]().toSerialized
        if log.isLoggable(Level.TRACE) then rx.subscribe(m => log.log(Level.TRACE, m.toString))
        rx
    }

/**
 * The shared message buses.
 *
 * Changes made by this instance and changes made by other instances travel on separate subjects, as in annosaurus.
 * Only [[RxSubject]] is forwarded to NATS, so a change learned from another instance can never be sent back out.
 */
object EventBus:

    /**
     * Changes committed by this instance, as [[org.mbari.oni.jpa.ChangeEvent]]s: from Hibernate's post-commit listener,
     * native bulk updates, and cache clears. Publish only after the change has committed, so subscribers never see
     * uncommitted data.
     *
     * Hibernate's listener can't see writes that bypass the entity lifecycle: native SQL, JPQL bulk UPDATE/DELETE, or
     * raw JDBC. Any `executeUpdate()` must publish a ChangeEvent here after it commits, or caches won't clear.
     */
    val RxSubject: Subject[Any] = new EventBus[Any]().rxSubject

    /** Changes made by other Oni instances, learned through NATS. Never forwarded to NATS. */
    val RemoteRxSubject: Subject[Any] = new EventBus[Any]().rxSubject

    /** Every change, local and remote. For consumers that react to both, such as the cache and SSE clients. */
    val AllChanges: Observable[Any] = Observable.merge(RxSubject, RemoteRxSubject)
