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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.hibernate.Hibernate;
import org.hibernate.event.spi.DeleteContext;
import org.hibernate.event.spi.DeleteEvent;
import org.hibernate.event.spi.DeleteEventListener;
import org.mbari.oni.etc.jdk.Logging;
import org.mbari.oni.etc.rxjava.EventBus;
import org.hibernate.event.spi.PostCommitDeleteEventListener;
import org.hibernate.event.spi.PostCommitInsertEventListener;
import org.hibernate.event.spi.PostCommitUpdateEventListener;
import org.hibernate.event.spi.PostDeleteEvent;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostUpdateEvent;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.proxy.HibernateProxy;

/**
 * Hibernate post-commit listener that publishes a {@link ChangeEvent} on {@link EventBus#RxSubject} for every entity that
 * was inserted, updated or deleted by a transaction that committed successfully. Nothing is published if the
 * transaction rolls back. Each event names the concept that owns the entity ({@link ConceptOwner}), read now, while the
 * entity is still at hand: after a delete the row is gone. It is registered by {@link ChangeNotifierIntegrator}.
 *
 * <p>A deleted entity's owner can't be read when the delete commits: {@link KeyNullifier}'s {@code @PostRemove}
 * callback has already set the ids of every deleted entity to null, the owning concept's included. When a whole branch
 * is deleted, that leaves every cascaded record pointing at a concept with a null id. So the owner is read earlier,
 * when the entity is removed ({@link #onDelete(DeleteEvent)}), which happens for explicit removes, cascades and orphan
 * removal alike, before any delete runs. It is kept until the delete commits and published then.
 */
public class CommitNotifier implements DeleteEventListener, PostCommitInsertEventListener,
        PostCommitUpdateEventListener, PostCommitDeleteEventListener {

    private static final Logging log = new Logging(CommitNotifier.class);

    /**
     * The owning concept of each removed entity, read when it was removed. Weak keys compare by identity (entities
     * override equals) and let go of entities whose removal never commits, e.g. when the transaction rolls back before
     * a flush.
     */
    private final Cache<Object, Long> removedOwners = Caffeine.newBuilder().weakKeys().build();

    @Override
    public void onDelete(DeleteEvent event) {
        captureOwner(event);
    }

    @Override
    public void onDelete(DeleteEvent event, DeleteContext transientEntities) {
        captureOwner(event);
    }

    /**
     * Runs after Hibernate's own delete listener, so the entity is loaded and scheduled for deletion, but nothing has
     * been deleted yet: every id is still set.
     */
    private void captureOwner(DeleteEvent event) {
        try {
            var entity = event.getObject() instanceof HibernateProxy proxy
                    ? proxy.getHibernateLazyInitializer().getImplementation()
                    : event.getObject();
            var entry = event.getSession().getPersistenceContextInternal().getEntry(entity);
            if (entry == null) return; // transient: nothing will be deleted
            var conceptId = ConceptOwner.idOfDeleted(entity, entry.getPersister(), entry.getLoadedState());
            if (conceptId != null) removedOwners.put(entity, conceptId);
        }
        catch (RuntimeException e) {
            // Never fail a delete over a notification. The owner is looked for again when the delete commits.
            log.atDebug().withCause(e).log(() -> "Could not read the owning concept of removed " + event.getObject());
        }
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        notify(ChangeEvent.Action.CREATED, event.getEntity(), event.getId(), ConceptOwner.idOf(event.getEntity()));
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        notify(ChangeEvent.Action.UPDATED, event.getEntity(), event.getId(), ConceptOwner.idOf(event.getEntity()));
    }

    @Override
    public void onPostDelete(PostDeleteEvent event) {
        // Read when the entity was removed: by now its owner's id may have been set to null (see the class comment)
        var conceptId = removedOwners.asMap().remove(event.getEntity());
        if (conceptId == null) {
            conceptId = ConceptOwner.idOfDeleted(event.getEntity(), event.getPersister(), event.getDeletedState());
        }
        notify(ChangeEvent.Action.DELETED, event.getEntity(), event.getId(), conceptId);
    }

    // Nothing to do when the commit fails: no change was made, so nothing is published
    @Override
    public void onPostInsertCommitFailed(PostInsertEvent event) {}

    @Override
    public void onPostUpdateCommitFailed(PostUpdateEvent event) {}

    @Override
    public void onPostDeleteCommitFailed(PostDeleteEvent event) {
        removedOwners.invalidate(event.getEntity());
    }

    @Override
    public boolean requiresPostCommitHandling(EntityPersister persister) {
        return true;
    }

    private void notify(ChangeEvent.Action action, Object entity, Object id, Long conceptId) {
        ChangeEvent.DataType.of(Hibernate.getClass(entity))
                .ifPresent(dataType -> EventBus.RxSubject().onNext(new ChangeEvent(action, dataType, id, conceptId)));
    }
}
