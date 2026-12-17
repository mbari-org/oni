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

package org.mbari.oni.jpa;

import org.hibernate.metamodel.mapping.AttributeMapping;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.proxy.HibernateProxy;
import org.hibernate.proxy.LazyInitializer;
import org.mbari.oni.etc.jdk.Logging;
import org.mbari.oni.jpa.entities.*;

/**
 * Finds the concept that owns a changed entity, from the entity itself. For deletes, {@link CommitNotifier} calls it
 * when the entity is removed, before the delete runs and before {@link KeyNullifier} clears the ids, and it never queries the database: an owner reached through a lazy proxy is read
 * from the proxy's identifier, and if reaching it would need a query, the owner is unknown (null).
 */
public final class ConceptOwner {

    private static final Logging log = new Logging(ConceptOwner.class);

    private ConceptOwner() {}

    /**
     * @return the owning concept's id, or null if the entity has no single owner (references, user accounts,
     *         preferences) or the owner can't be read without a query
     */
    public static Long idOf(Object entity) {
        try {
            return switch (entity) {
                case ConceptEntity c -> idOfConcept(c);
                case ConceptNameEntity n -> idOfConcept(n.getConcept());
                case ConceptMetadataEntity m -> idOfMetadata(m);
                case HistoryEntity h -> idOfMetadata(h.getConceptMetadata());
                case LinkRealizationEntity l -> idOfMetadata(l.getConceptMetadata());
                case LinkTemplateEntity l -> idOfMetadata(l.getConceptMetadata());
                case MediaEntity m -> idOfMetadata(m.getConceptMetadata());
                case null, default -> null;
            };
        }
        catch (RuntimeException e) {
            log.atDebug().withCause(e).log(() -> "Could not read the owning concept of " + entity);
            return null;
        }
    }

    /**
     * The owner of a deleted entity. Code that deletes a record usually detaches it from its owner first (e.g.
     * {@code ConceptMetadataEntity.removeMedia} sets the media's conceptMetadata to null), so the entity may no longer
     * point at it. Hibernate's loaded (or deleted) state is the entity as it was loaded, which still does.
     *
     * @param persister    the deleted entity's persister
     * @param deletedState the entity's state as loaded: {@code EntityEntry.getLoadedState()} or
     *                     {@code PostDeleteEvent.getDeletedState()}
     */
    public static Long idOfDeleted(Object entity, EntityPersister persister, Object[] deletedState) {
        Long id = idOf(entity);
        if (id != null || deletedState == null) return id;
        try {
            return switch (stateValue(persister, deletedState, "conceptMetadata")) {
                case ConceptMetadataEntity m -> idOfMetadata(m);
                case null, default -> switch (stateValue(persister, deletedState, "concept")) {
                    case ConceptEntity c -> idOfConcept(c);
                    case null, default -> null;
                };
            };
        }
        catch (RuntimeException e) {
            log.atDebug().withCause(e).log(() -> "Could not read the owning concept of deleted " + entity);
            return null;
        }
    }

    /** The value of an attribute in an entity's state array, or null if the entity has no such attribute */
    private static Object stateValue(EntityPersister persister, Object[] state, String attribute) {
        AttributeMapping mapping = persister.findAttributeMapping(attribute);
        if (mapping == null) return null;
        int position = mapping.getStateArrayPosition();
        return position >= 0 && position < state.length ? state[position] : null;
    }

    /** A concept's id. Read from the identifier of a proxy, which doesn't initialize it. */
    private static Long idOfConcept(ConceptEntity concept) {
        if (concept == null) return null;
        if (concept instanceof HibernateProxy proxy) {
            return (Long) proxy.getHibernateLazyInitializer().getInternalIdentifier();
        }
        return concept.getId();
    }

    /** The concept that owns this metadata. Null if the metadata is an uninitialized proxy: reading it would query. */
    private static Long idOfMetadata(ConceptMetadataEntity metadata) {
        if (metadata == null) return null;
        if (metadata instanceof HibernateProxy proxy) {
            LazyInitializer initializer = proxy.getHibernateLazyInitializer();
            if (initializer.isUninitialized()) return null;
            metadata = (ConceptMetadataEntity) initializer.getImplementation();
        }
        return idOfConcept(metadata.getConcept());
    }
}
