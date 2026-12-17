# SSE events

Status: implemented on branch `SSE-endpoint`. The format may change before release. The event format and the SSE classes are shared with annosaurus (see `SSE-Shared.md`).

ONI streams notifications about committed changes to concept data over Server-Sent Events (SSE). Any client can connect: a web app, a service, or a script. Events are hints. Each one says that something changed and, when ONI can tell, which concept it belongs to. Clients fetch the data they need from the REST API. Events never carry the data itself.

The stream has no filters. Every connected client receives every concept-data event.

## Endpoint and configuration

- `GET /v1/events` returns `text/event-stream`. The path assumes the default context path `/v1`.
- Requires a JWT, from the API key (`POST /v1/auth`) or a user login (`POST /v1/auth/login`). Send it as `Authorization: Bearer <jwt>`, or as `?token=<jwt>` from a browser `EventSource`, which can't set headers. Without a valid token the response is `401` with `WWW-Authenticate: Bearer`, and no stream is opened. Tokens expire after a day; an open stream isn't closed when its token expires, but a reconnect needs a valid one. `token` values are redacted from logged URIs.
- No CORS headers. A browser client must be same-origin or proxied, as the rest of the API is.
- The path is fixed at `events`, relative to the context path, as in annosaurus.
- Settings live in the `messaging.sse` block of `oni/src/main/resources/reference.conf`, as in annosaurus:
  - `messaging.sse.enable` (`MESSAGING_SSE_ENABLE`, default `true`). When false, the route is not registered, so the endpoint returns 404.
  - `messaging.sse.keepalive` (`MESSAGING_SSE_KEEPALIVE`, default `30 seconds`). How often `: ping` is sent. A HOCON duration; a bare number means milliseconds. It must be positive.
- ONI logs the route at startup, labelled as server-sent events.

## Connection lifecycle

1. The first line of the stream is `retry: 3000`, so EventSource reconnects after three seconds.
2. The server then subscribes the connection to the broadcaster and sends a `sync` event.
3. `created`, `updated`, `deleted` and `reload` events follow as they are published.
4. Every 30 seconds, every client receives a comment line, `: ping`. EventSource ignores it.
5. A client is dropped when it can't keep up: more than 1,000 frames are waiting for its event loop, or its outgoing buffer fills because it has stopped reading. ONI releases its subscription straight away and closes its connection. The client reconnects and gets a new `sync`.

The subscription is made before the `sync` is sent. So a change committed before the `sync` is visible to any read that starts after it, and a change committed after the subscription reaches the client as an event (or inside a `reload`).

There are no event ids and no replay. A reconnect starts a new stream, and its `sync` is the only catch-up.

## Events

### sync

Sent once per connection:

```
event: sync
data: {}
```

Anything may have changed since the client last saw the stream. The client should refresh everything it shows. The `data` line is required. Without it, EventSource won't dispatch the event.

### created, updated, deleted

One record changed. The event is named after the action, in lower case.

```
event: updated
data: {"action":"Updated","dataType":"Media","conceptId":42,"recordId":"17"}
```

- `action`: `Created`, `Updated`, or `Deleted` (UpperCamelCase, like annosaurus), the same as the event name.
- `dataType`: `Concept`, `ConceptMetadata`, `ConceptName`, `Media`, `LinkRealization`, `LinkTemplate`, `Reference`, or `History`. User accounts and preferences are never sent.
- `conceptId` (optional): the concept that owns the changed record. See Concept identification.
- `recordId`: the primary key of the changed record.

Optional fields are omitted when they have no value. Clients should ignore unknown fields and unknown `dataType` values.

An event without `conceptId` (only `Reference`, which many concepts share) means refresh whatever of that `dataType` the client shows. It never means refresh everything; that is what `reload` is for.

### reload

Many records changed, or ONI can't say which. With empty data, anything may have changed, and the client refreshes everything:

```
event: reload
data: {}
```

ONI sends it when events were dropped under load, after `POST /v1/cache/clear`, and when the NATS subscription is made or restored.

A bulk change to one type (`toconcept/rename` on link realizations or link templates) sends a `reload` scoped by `action` and `dataType`. The client refreshes whatever of that type it shows:

```
event: reload
data: {"action":"Updated","dataType":"LinkRealization"}
```

### Heartbeat

`: ping` every 30 seconds. Ignore it.

## What produces events

- **Committed changes made through ONI.** A Hibernate post-commit listener (`CommitNotifier`) publishes one event per inserted, updated, or deleted record of a covered type, after the commit. Rolled-back work produces nothing.
- **Native bulk renames.** `toconcept/rename` on link realizations and link templates publishes one change with no `recordId`, sent as a scoped `reload`.
- **Cache clear.** `POST /v1/cache/clear` (administrator login) publishes a concept change with no id, sent as `reload {}`.
- **Other ONI instances**, when NATS messaging is enabled (`messaging.nats.enable`, off by default). Each instance forwards its own concept-data changes to NATS. Other instances publish them on a separate remote stream (`EventBus.RemoteRxSubject`), which reaches SSE clients the same way. Only this instance's own stream is forwarded to NATS, so a remote change is never sent back out. Every NATS (re)connect, including the first after startup, publishes a `reload {}`, because changes made while disconnected may have been missed. Messages published while an instance is disconnected from NATS are lost.
- **Not produced:** direct database edits (SQL tools, migrations). After one, an administrator calls `POST /v1/cache/clear`.
- **One logical change can produce several events.** Adding media, for example, emits a `Media` event and a `History` event.
- **Pending requests.** A delete requested by a non-administrator is recorded as a `History` event, and the data changes when an administrator approves it. Edits by maintainers are applied and also recorded as `History`.

## Concept identification

The owning concept is read from the changed entity (`ConceptOwner`, called by `CommitNotifier`). Nothing is read from the database. For creates and updates it is read when the change commits. For deletes it is read earlier, when the entity is removed (Hibernate's `DELETE` event, which also fires for cascades and orphan removal), and kept until the delete commits. By commit time `KeyNullifier` has set the ids of all deleted entities to null, so when a whole branch is deleted the owning concept no longer has an id. If the entity was detached from its owner before removal, its loaded state still names the owner.

- `Concept`: the concept itself.
- `ConceptMetadata`, `ConceptName`, `Media`, `LinkRealization`, `LinkTemplate`, `History`: the concept the record belongs to.

The id travels on `ChangeEvent.conceptId`, and in the NATS message, so changes from other instances have it too.

A `created`, `updated` or `deleted` event has no `conceptId` when:

- the type is `Reference`, because a reference is shared by many concepts;
- the owner can't be read without a query (an unloaded `ConceptMetadata` proxy). This hasn't been seen in practice.

A change with no record id at all is sent as `reload` (see above).

## Delivery

- Events are queued after commit, and one background thread (`SseBroadcaster`) sends them. Publishing never waits for clients.
- Events queued together form a batch. Identical events in a batch are sent once.
- Events are sent in the order they were queued.
- While no client is connected, nothing is queued.
- The queue holds 1,000 events. When an offer overflows, it is counted. Before processing another batch, ONI drains the pending queue and sends one `reload {}` to cover the dropped and drained events. Events queued after that are sent normally. The overflow is logged at WARN.
- The same thread sends `: ping` to every client every `keepalive`, through the same fan-out, so a ping can't be written in the middle of an event.
- Nothing is stored. Events have no ids and are not replayed.
- Every write to a client, including `retry`, `sync` and `: ping`, runs on that client's Vert.x context. Each connection has a queue of frames waiting for its event loop (at most 1,000), drained by at most one scheduled task, so a busy event loop can't collect an unbounded backlog. Written from another thread, `writeQueueFull` reports full under any burst and would drop clients that are reading.

## Implementation

- `org.mbari.oni.etc.sse`. `SSE`, `SseBroadcaster` and `SseConfig`, and the general part of `SseObservable`, are copies of annosaurus's classes; keep them alike.
  - `SSE`: the Vert.x route handler. Headers, the `retry` and `sync` frames, the per-connection queue, dropping slow clients. `SSE.autowire` builds it from the settings.
  - `SseBroadcaster`: the bounded queue, batching, fan-out, heartbeat, and overflow.
  - `SseObservable`: formats frames. Its `apply`, which turns `ChangeEvent`s into events, is ONI's.
  - `SseMessage`: the JSON data of `created`, `updated`, `deleted` and a scoped `reload`.
  - `SseConfig`: the settings type.
- `org.mbari.oni.config.AppConfig`: loads the `messaging.sse` settings.
- `org.mbari.oni.Main`: registers the route with `SSE.autowire(AppConfig.DefaultSseConfig, EventBus.AllChanges)`.
- `org.mbari.oni.etc.rxjava.EventBus`: `RxSubject` carries this instance's changes, `RemoteRxSubject` other instances' changes, and `AllChanges` merges the two. Adapted from annosaurus.
- `org.mbari.oni.jpa.ChangeEvent`, `CommitNotifier`, `ConceptOwner`: publication, with the owning concept (in `oni/src/main/java`).
- `org.mbari.oni.etc.nats.Nats`, `NatsObservable`: cross-instance relay, on one connection. `Nats` is shared with annosaurus.
- `org.mbari.oni.endpoints.CacheEndpoints`: `POST /v1/cache/clear`.
- `org.mbari.oni.cache.KnowledgebaseCache` also subscribes to `EventBus.AllChanges`, but only to clear its own cache.

## Known limitations

- **No connection limit.** Anyone with a valid token can connect, as many times as they like.
- **No metrics.** Connections, queue depth, and drops appear only in logs.
- **Blind spots.** Direct database edits are not announced. Multi-instance delivery depends on NATS.

## Client guidance

- Listen for `sync`, `created`, `updated`, `deleted` and `reload` with `addEventListener`. `onmessage` receives none of them.
- On `sync` or `reload {}`, refresh everything the client shows. On a scoped `reload`, refresh whatever of that `dataType` it shows.
- On `created`, `updated` or `deleted` with `conceptId`, fetch that concept with `GET /v1/concept/id/{conceptId}` and update it. A 404 means it no longer exists. Without `conceptId`, refresh whatever of that `dataType` the client shows.
- If the client shows trees, a change to a concept's parent also changes two parents' children lists. Refresh both.
- Open the stream and load data in either order. Every `sync` triggers a refresh, so the result is correct either way.
- If a refresh starts while another is in flight, discard the older result.
- If nothing arrives for 90 seconds, including heartbeats, treat the connection as dead and reconnect.
- Events are hints. Don't treat an event's contents as the data.

## Versioning

The format is under development. Fields and event types may be added. Clients should ignore what they don't recognise.
