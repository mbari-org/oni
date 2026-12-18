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

package org.mbari.oni.jpa

import org.hibernate.Hibernate
import org.mbari.oni.domain.ConceptNameTypes
import org.mbari.oni.etc.jdk.Strings
import org.mbari.oni.etc.rxjava.EventBus
import org.mbari.oni.jpa.ChangeEvent.{Action, DataType}
import org.mbari.oni.jpa.EntityManagerFactories.*
import org.mbari.oni.jpa.entities.*

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

/**
 * Every committed change carries the id of the concept that owns the changed record, read from the entity when the
 * change commits. That includes deletes, when the row is already gone. Reading it must never query the database: the
 * delete tests check that the owner's lazy proxy is still uninitialized afterwards.
 */
trait ChangeEventOwnerSuite extends DatabaseFunSuite with DataInitializer:

    /** Runs fn and returns the events published on the EventBus while it ran */
    private def capture[T](fn: => T): (T, Seq[ChangeEvent]) =
        val events       = new CopyOnWriteArrayList[ChangeEvent]()
        val subscription = EventBus.RxSubject.ofType(classOf[ChangeEvent]).subscribe(e => events.add(e))
        try
            val result = fn
            (result, events.asScala.toSeq)
        finally subscription.dispose()

    private def run[T](fn: jakarta.persistence.EntityManager => T): T =
        entityManagerFactory.transaction(fn) match
            case Left(e)  => throw e
            case Right(t) => t

    /** The owning concept id of the one event for this record */
    private def ownerOf(events: Seq[ChangeEvent], action: Action, dataType: DataType, id: Any): Option[Long] =
        val matching = events.filter(e => e.action() == action && e.dataType() == dataType && e.id() == id)
        assertEquals(matching.size, 1, s"Expected one $action $dataType $id in $events")
        Option(matching.head.conceptId()).map(_.longValue())

    private def rootId(root: ConceptEntity): Option[Long] = Some(root.getId.longValue())

    private def addSynonym(root: ConceptEntity): Long =
        run(em =>
            val name = new ConceptNameEntity()
            name.setName(Strings.random(12))
            name.setNameType(ConceptNameTypes.SYNONYM.getType)
            em.find(classOf[ConceptEntity], root.getId).addConceptName(name)
            em.persist(name)
            name
        ).getId

    private def addMedia(root: ConceptEntity): Long =
        run(em =>
            val media = new MediaEntity()
            media.setUrl(s"https://example.com/${Strings.random(10)}.png")
            media.setCaption("a test image")
            media.setType("image")
            media.setPrimary(false)
            em.find(classOf[ConceptEntity], root.getId).getConceptMetadata.addMedia(media)
            em.persist(media)
            media
        ).getId

    // --- creates

    test("a created concept owns itself") {
        val (root, events) = capture(init(2, 1))
        assertEquals(ownerOf(events, Action.CREATED, DataType.CONCEPT, root.getId), rootId(root))
    }

    test("created names and metadata carry their concept") {
        val (root, events) = capture(init(2, 1))
        val nameId         = root.getPrimaryConceptName.getId
        assertEquals(ownerOf(events, Action.CREATED, DataType.CONCEPT_NAME, nameId), rootId(root))
        val metadataId     = root.getConceptMetadata.getId
        assertEquals(ownerOf(events, Action.CREATED, DataType.CONCEPT_METADATA, metadataId), rootId(root))
    }

    test("created history, link realizations and link templates carry their concept") {
        val (root, events) = capture(init(1, 1))
        val metadata       = root.getConceptMetadata
        val historyId      = metadata.getHistories.asScala.head.getId
        assertEquals(ownerOf(events, Action.CREATED, DataType.HISTORY, historyId), rootId(root))
        val realizationId  = metadata.getLinkRealizations.asScala.head.getId
        assertEquals(ownerOf(events, Action.CREATED, DataType.LINK_REALIZATION, realizationId), rootId(root))
        val templateId     = metadata.getLinkTemplates.asScala.head.getId
        assertEquals(ownerOf(events, Action.CREATED, DataType.LINK_TEMPLATE, templateId), rootId(root))
    }

    test("a created media carries its concept") {
        val root              = init(2, 1)
        val (mediaId, events) = capture(addMedia(root))
        assertEquals(ownerOf(events, Action.CREATED, DataType.MEDIA, mediaId), rootId(root))
    }

    // --- updates

    test("an updated concept name carries its concept, without loading it") {
        val root        = init(2, 1)
        val nameId      = addSynonym(root)
        val (name, events) = capture(
            run(em =>
                val n = em.find(classOf[ConceptNameEntity], nameId)
                n.setName(Strings.random(12))
                n
            )
        )
        assertEquals(ownerOf(events, Action.UPDATED, DataType.CONCEPT_NAME, nameId), rootId(root))
        assert(!Hibernate.isInitialized(name.getConcept), "Reading the owner loaded the concept")
    }

    test("an updated media carries its concept") {
        val root        = init(2, 1)
        val mediaId     = addMedia(root)
        val (_, events) = capture(run(em => em.find(classOf[MediaEntity], mediaId).setCaption("changed")))
        assertEquals(ownerOf(events, Action.UPDATED, DataType.MEDIA, mediaId), rootId(root))
    }

    // --- deletes, when the row is already gone after the commit

    test("a deleted concept name carries its concept, without loading it") {
        val root           = init(2, 1)
        val nameId         = addSynonym(root)
        val (name, events) = capture(
            run(em =>
                val n = em.find(classOf[ConceptNameEntity], nameId)
                em.remove(n)
                n
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.CONCEPT_NAME, nameId), rootId(root))
        assert(!Hibernate.isInitialized(name.getConcept), "Reading the owner loaded the concept")
    }

    test("a concept name deleted through its concept, which detaches it first, carries its concept") {
        val root        = init(2, 1)
        val nameId      = addSynonym(root)
        val (_, events) = capture(
            run(em =>
                val n = em.find(classOf[ConceptNameEntity], nameId)
                n.getConcept.removeConceptName(n)
                em.remove(n)
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.CONCEPT_NAME, nameId), rootId(root))
    }

    test("a deleted media carries its concept") {
        val root        = init(2, 1)
        val mediaId     = addMedia(root)
        val (_, events) = capture(
            run(em =>
                val media = em.find(classOf[MediaEntity], mediaId)
                media.getConceptMetadata.removeMedia(media)
                em.remove(media)
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.MEDIA, mediaId), rootId(root))
    }

    test("a deleted link realization carries its concept") {
        val root          = init(1, 1)
        val realizationId = root.getConceptMetadata.getLinkRealizations.asScala.head.getId
        val (_, events)   = capture(
            run(em =>
                val link = em.find(classOf[LinkRealizationEntity], realizationId)
                link.getConceptMetadata.removeLinkRealization(link)
                em.remove(link)
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.LINK_REALIZATION, realizationId), rootId(root))
    }

    test("a deleted link template carries its concept") {
        val root        = init(1, 1)
        val templateId  = root.getConceptMetadata.getLinkTemplates.asScala.head.getId
        val (_, events) = capture(
            run(em =>
                val link = em.find(classOf[LinkTemplateEntity], templateId)
                link.getConceptMetadata.removeLinkTemplate(link)
                em.remove(link)
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.LINK_TEMPLATE, templateId), rootId(root))
    }

    test("a deleted history carries its concept") {
        val root        = init(1, 1)
        val historyId   = root.getConceptMetadata.getHistories.asScala.head.getId
        val (_, events) = capture(
            run(em =>
                val history = em.find(classOf[HistoryEntity], historyId)
                history.getConceptMetadata.removeHistory(history)
                em.remove(history)
            )
        )
        assertEquals(ownerOf(events, Action.DELETED, DataType.HISTORY, historyId), rootId(root))
    }

    test("deleting a branch: every concept and cascaded record carries its own concept, though the owner is gone too") {
        // Depth 3 with breadth 2: the root's child has children of its own, and every node has names, metadata,
        // media, history, link realizations and link templates
        val root = init(3, 2)

        // Every record in the branch, with the concept that owns it, read before the delete
        val (branchName, expected) = run(em =>
            val branch = em.find(classOf[ConceptEntity], root.getId).getChildConcepts.asScala.head
            def records(c: ConceptEntity): Seq[((DataType, Any), Long)] =
                val owner    = c.getId.longValue()
                val metadata = c.getConceptMetadata
                Seq((DataType.CONCEPT, c.getId), (DataType.CONCEPT_METADATA, metadata.getId)).map(_ -> owner) ++
                    c.getConceptNames.asScala.map(n => (DataType.CONCEPT_NAME, n.getId) -> owner) ++
                    metadata.getMedias.asScala.map(m => (DataType.MEDIA, m.getId) -> owner) ++
                    metadata.getHistories.asScala.map(h => (DataType.HISTORY, h.getId) -> owner) ++
                    metadata.getLinkRealizations.asScala.map(l => (DataType.LINK_REALIZATION, l.getId) -> owner) ++
                    metadata.getLinkTemplates.asScala.map(l => (DataType.LINK_TEMPLATE, l.getId) -> owner) ++
                    c.getChildConcepts.asScala.flatMap(records)
            (branch.getPrimaryConceptName.getName, records(branch).toMap)
        )
        assert(expected.keys.count(_._1 == DataType.CONCEPT) > 1, "The branch should have more than one concept")

        val (_, events) = capture(conceptService.deleteByName(branchName).fold(e => throw e, identity))

        for ((dataType, id), owner) <- expected do
            assertEquals(ownerOf(events, Action.DELETED, dataType, id), Some(owner), s"Owner of deleted $dataType $id")
    }

    // --- no owner

    test("explicit events with no record, such as bulk updates, have no concept") {
        assertEquals(ChangeEvent(Action.UPDATED, DataType.LINK_REALIZATION, null).conceptId(), null)
    }
