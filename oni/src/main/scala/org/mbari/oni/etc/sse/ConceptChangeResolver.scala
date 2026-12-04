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

import jakarta.persistence.{EntityManager, EntityManagerFactory}
import org.mbari.oni.etc.jdk.Loggers.given
import org.mbari.oni.jpa.ChangeEvent.DataType
import org.mbari.oni.jpa.EntityManagerFactories.*
import org.mbari.oni.jpa.entities.*

import scala.util.control.NonFatal

/**
 * Resolves the concept that owns a changed record, so a change message can name the concept a client should refresh.
 * Resolution is best-effort: None means the client should refresh broadly. That happens for deleted records (the row
 * is gone), bulk changes (no record id), REFERENCE changes (many concepts share a reference), and lookups that fail.
 */
class ConceptChangeResolver(entityManagerFactory: EntityManagerFactory):

    private val log = System.getLogger(getClass.getName)

    /**
     * @return
     *   The owning concept's id and primary name (the name is None for a concept with no primary name), or None if the
     *   owning concept could not be resolved
     */
    def resolve(dataType: DataType, recordId: Object): Option[(Long, Option[String])] =
        asLong(recordId).flatMap: id =>
            try
                entityManagerFactory
                    .readOnlyTransaction(em => findConcept(em, dataType, id).map(conceptIdAndName))
                    .toOption
                    .flatten
            catch
                case NonFatal(e) =>
                    log.atDebug.withCause(e).log(s"Failed to resolve concept for $dataType $id")
                    None

    /** A missing row gives None rather than an exception, which would be logged as an error */
    private def findConcept(em: EntityManager, dataType: DataType, id: Long): Option[ConceptEntity] =
        dataType match
            case DataType.CONCEPT          => Option(em.find(classOf[ConceptEntity], id))
            case DataType.CONCEPT_METADATA => Option(em.find(classOf[ConceptMetadataEntity], id)).map(_.getConcept())
            case DataType.CONCEPT_NAME     => Option(em.find(classOf[ConceptNameEntity], id)).map(_.getConcept())
            case DataType.HISTORY          =>
                Option(em.find(classOf[HistoryEntity], id)).map(_.getConceptMetadata().getConcept())
            case DataType.LINK_REALIZATION =>
                Option(em.find(classOf[LinkRealizationEntity], id)).map(_.getConceptMetadata().getConcept())
            case DataType.LINK_TEMPLATE    =>
                Option(em.find(classOf[LinkTemplateEntity], id)).map(_.getConceptMetadata().getConcept())
            case DataType.MEDIA            =>
                Option(em.find(classOf[MediaEntity], id)).map(_.getConceptMetadata().getConcept())
            case _                         => None

    private def conceptIdAndName(concept: ConceptEntity): (Long, Option[String]) =
        concept.getId.longValue() -> Option(concept.getPrimaryConceptName).map(_.getName)

    private def asLong(recordId: Object): Option[Long] =
        recordId match
            case null              => None
            case l: java.lang.Long => Some(l.longValue())
            case n: Number         => Some(n.longValue())
            case s: String         => s.toLongOption
            case _                 => None
