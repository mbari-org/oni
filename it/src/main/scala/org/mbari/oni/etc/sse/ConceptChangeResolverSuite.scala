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

import org.mbari.oni.jpa.ChangeEvent.DataType
import org.mbari.oni.jpa.EntityManagerFactories.*
import org.mbari.oni.jpa.entities.{ConceptEntity, MediaEntity}
import org.mbari.oni.jpa.{DataInitializer, DatabaseFunSuite}

import scala.jdk.CollectionConverters.*

trait ConceptChangeResolverSuite extends DatabaseFunSuite with DataInitializer:

    private lazy val resolver = ConceptChangeResolver(entityManagerFactory)

    test("a concept resolves to itself") {
        val root = init(2, 1)
        assertEquals(
            resolver.resolve(DataType.CONCEPT, root.getId),
            Some(root.getId.longValue() -> Option(root.getPrimaryConceptName).map(_.getName))
        )
    }

    test("a concept name resolves to its concept") {
        val root = init(2, 1)
        val name = root.getConceptNames.asScala.head
        assertEquals(resolver.resolve(DataType.CONCEPT_NAME, name.getId).map(_._1), Some(root.getId.longValue()))
    }

    test("concept metadata resolves to its concept") {
        val root = init(1, 1)
        assertEquals(
            resolver.resolve(DataType.CONCEPT_METADATA, root.getConceptMetadata.getId).map(_._1),
            Some(root.getId.longValue())
        )
    }

    test("history resolves to its concept") {
        val root      = init(1, 1)
        val historyId = root.getConceptMetadata.getHistories.asScala.head.getId
        assertEquals(resolver.resolve(DataType.HISTORY, historyId).map(_._1), Some(root.getId.longValue()))
    }

    test("link realization resolves to its concept") {
        val root              = init(1, 1)
        val linkRealizationId = root.getConceptMetadata.getLinkRealizations.asScala.head.getId
        assertEquals(
            resolver.resolve(DataType.LINK_REALIZATION, linkRealizationId).map(_._1),
            Some(root.getId.longValue())
        )
    }

    test("link template resolves to its concept") {
        val root           = init(1, 1)
        val linkTemplateId = root.getConceptMetadata.getLinkTemplates.asScala.head.getId
        assertEquals(
            resolver.resolve(DataType.LINK_TEMPLATE, linkTemplateId).map(_._1),
            Some(root.getId.longValue())
        )
    }

    test("media resolves to its concept") {
        val root    = init(2, 1)
        val mediaId = entityManagerFactory
            .transaction(em =>
                val concept = em.find(classOf[ConceptEntity], root.getId)
                val media   = new MediaEntity()
                media.setUrl("https://example.com/image.png")
                media.setCaption("a test image")
                media.setType("image")
                media.setPrimary(true)
                concept.getConceptMetadata.addMedia(media)
                em.persist(media)
                media.getId
            )
            .toOption
            .get
        assertEquals(resolver.resolve(DataType.MEDIA, mediaId).map(_._1), Some(root.getId.longValue()))
    }

    test("a deleted media resolves to None") {
        val root    = init(2, 1)
        val mediaId = entityManagerFactory
            .transaction(em =>
                val concept = em.find(classOf[ConceptEntity], root.getId)
                val media   = new MediaEntity()
                media.setUrl("https://example.com/deleted.png")
                media.setCaption("a deleted image")
                media.setType("image")
                media.setPrimary(false)
                concept.getConceptMetadata.addMedia(media)
                em.persist(media)
                media.getId
            )
            .toOption
            .get
        entityManagerFactory
            .transaction(em =>
                val media = em.find(classOf[MediaEntity], mediaId)
                em.find(classOf[ConceptEntity], root.getId).getConceptMetadata.removeMedia(media)
                em.remove(media)
            )
            .toOption
            .get
        assertEquals(resolver.resolve(DataType.MEDIA, mediaId), None)
    }

    test("a reference has no owning concept") {
        init(2, 1)
        assertEquals(resolver.resolve(DataType.REFERENCE, java.lang.Long.valueOf(1)), None)
    }

    test("an unknown record id resolves to None") {
        init(2, 1)
        assertEquals(resolver.resolve(DataType.CONCEPT, java.lang.Long.valueOf(Long.MaxValue)), None)
    }

    test("a null id resolves to None") {
        init(2, 1)
        assertEquals(resolver.resolve(DataType.CONCEPT, null), None)
    }

    test("a string id resolves like a long") {
        val root = init(2, 1)
        assertEquals(
            resolver.resolve(DataType.CONCEPT, root.getId.toString).map(_._1),
            Some(root.getId.longValue())
        )
    }
