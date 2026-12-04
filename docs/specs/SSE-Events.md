# SSE events

Status: implemented on branch `SSE-endpoint`. The format may change before release.

ONI streams notifications about committed changes to concept data over Server-Sent Events (SSE). Any client can connect: a web app, a service, or a script. Events are hints. Each one says that something changed and, when ONI can tell, which concept it belongs to. Clients fetch the data they need from the REST API. Events never carry the data itself.

The stream has no filters. Every connected client receives every concept-data event.

## Endpoint and configuration

- `GET /v1/events` returns `text/event-stream`. The path assumes the default context path `/v1`.
- No authentication, and no CORS headers. A browser client must be same-origin or proxied, as the rest of the API is.
- Settings live in the `sse` block of `oni/src/main/resources/reference.conf`:
  - `sse.enable` (`SSE_ENABLE`, default `true`). When false, the route is not registered, so the endpoint returns 404.
  - `sse.path` (`SSE_PATH`, default `events`). Relative to the context path.
  - `sse.heartbeat` (`SSE_HEARTBEAT`, default `30 seconds`). A HOCON duration; a bare number means milliseconds.
- ONI logs the route at startup, labelled as server-sent events.

## Connection lifecycle

1. The first line of the stream is `retry: 3000`, so EventSource reconnects after three seconds.
2. The server then registers the client and sends a `sync` event.
3. Change events follow as they are published.
4. Every 30 seconds, every client receives a comment line, `: ping`. EventSource ignores it.
5. A client is dropped when a write to it fails, or when its outgoing buffer fills because it has stopped reading. ONI closes that connection. The client reconnects and gets a new `sync`.

Registration happens before the `sync` is sent. So a change committed before the `sync` is visible to any read that starts after it, and a change committed after registration reaches the client as an event (or inside a refresh-everything). A change event can arrive just before the `sync`. Both trigger a refresh, so the order doesn't matter.

There are no event ids and no replay. A reconnect starts a new stream, and its `sync` is the only catch-up.

## Events

### sync

Sent once per connection:

```
event: sync
data: {}
```

Anything may have changed since the client last saw the stream. The client should refresh everything it shows. The `data` line is required. Without it, EventSource won't dispatch the event.

### change

```
event: change
data: {"action":"UPDATED","dataType":"MEDIA","conceptId":42,"conceptName":"Lophogastrida","recordId":"17"}
```

- `action`: `CREATED`, `UPDATED`, or `DELETED`.
- `dataType`: `CONCEPT`, `CONCEPT_METADATA`, `CONCEPT_NAME`, `MEDIA`, `LINK_REALIZATION`, `LINK_TEMPLATE`, `REFERENCE`, or `HISTORY`. User accounts and preferences are never sent.
- `conceptId` (optional): the concept that owns the changed data. See Concept identification.
- `conceptName` (optional): the concept's primary name when the message was built. Names change, so key on `conceptId`.
- `recordId` (optional): the primary key of the changed record. Absent for bulk changes.

Optional fields are omitted when they have no value. Clients should ignore unknown fields and unknown `dataType` values.

A `change` without `conceptId` means refresh everything:

```
event: change
data: {"action":"UPDATED","dataType":"CONCEPT"}
```

ONI sends one when a change can't be tied to a concept, when events were dropped under load, and after `POST /v1/cache/clear`. The `action` and `dataType` on it carry no meaning.

### Heartbeat

`: ping` every 30 seconds. Ignore it.

## What produces events

- **Committed changes made through ONI.** A Hibernate post-commit listener (`CommitNotifier`) publishes one event per inserted, updated, or deleted record of a covered type, after the commit. Rolled-back work produces nothing.
- **Native bulk renames.** `toconcept/rename` on link realizations and link templates publishes one change with no `conceptId` and no `recordId`.
- **Cache clear.** `POST /v1/cache/clear` (administrator login) publishes a refresh-everything.
- **Other ONI instances**, when NATS messaging is enabled (`messaging.nats.enable`, off by default). Each instance forwards its own concept-data changes to NATS. Other instances republish them as remote events, which reach SSE clients the same way. Every NATS (re)connect, including the first after startup, publishes a refresh-everything, because changes made while disconnected may have been missed. Messages published while an instance is disconnected from NATS are lost.
- **Not produced:** direct database edits (SQL tools, migrations). After one, an administrator calls `POST /v1/cache/clear`.
- **One logical change can produce several events.** Adding media, for example, emits a `MEDIA` event and a `HISTORY` event.
- **Pending requests.** A delete requested by a non-administrator is recorded as a `HISTORY` event, and the data changes when an administrator approves it. Edits by maintainers are applied and also recorded as `HISTORY`.

## Concept identification

When the message is built, ONI reads the database once to find the owning concept:

- `CONCEPT`: the concept itself.
- `CONCEPT_METADATA`, `CONCEPT_NAME`, `MEDIA`, `LINK_REALIZATION`, `LINK_TEMPLATE`, `HISTORY`: the concept the record belongs to.

A message has no `conceptId`, and so means refresh everything, when:

- the record is gone, which covers deleted concepts and deleted child records;
- the owning concept can't be found;
- the change has no record id (bulk renames);
- the type is `REFERENCE`, because a reference is shared by many concepts.

## Delivery

- Events are queued after commit, and one background thread sends them. Publishing never waits for clients.
- Events queued together form a batch. Identical events in a batch are sent once.
- Events are sent in the order they were queued.
- The queue holds 1,000 events. When an offer overflows, it is counted. Before processing another batch, ONI drains the pending queue and sends one refresh-everything message to cover the dropped and drained events. Entries left in the queue are sent after the refresh. The overflow is logged at WARN.
- Nothing is stored. Events have no ids and are not replayed.

## Implementation

- `org.mbari.oni.etc.sse`:
  - `SseRoutes`: HTTP handler, headers, the `retry` line, client registration, and the per-client write adapter.
  - `SseBroadcaster`: the queue, batching, fan-out, heartbeat, overflow, and the client registry.
  - `SseMessage`: the JSON shape and the refresh-everything message.
  - `ConceptChangeResolver`: the owning-concept lookup.
  - `SseConfig`: the settings type.
- `org.mbari.oni.config.AppConfig`: loads the `sse` settings.
- `org.mbari.oni.Main`: registers the route, starts the heartbeat timer, and closes the broadcaster on shutdown.
- `org.mbari.oni.jpa.ChangeBus`, `ChangeEvent`, `CommitNotifier`: publication (in `oni/src/main/java`).
- `org.mbari.oni.etc.nats.NatsBridge`, `NatsSubscriber`: cross-instance relay.
- `org.mbari.oni.endpoints.CacheEndpoints`: `POST /v1/cache/clear`.
- `org.mbari.oni.cache.KnowledgebaseCache` also subscribes to `ChangeBus`, but only to clear its own cache.

## Known limitations

- **Threads.** Changes are written by the broadcaster thread. The `sync` on connect and the heartbeat are written from Vert.x event-loop threads. Vert.x objects are normally used on their event loop. This has not been checked under load.
- **Compression.** Compression is enabled for every response, including this one. Whether it delays events has not been checked.
- **No limits.** There is no connection limit and no authentication. Anyone can connect.
- **No metrics.** Connections, queue depth, and drops appear only in logs.
- **Cost.** Each event costs one database read, even when no client is connected.
- **Blind spots.** Direct database edits are not announced. Multi-instance delivery depends on NATS.

## Client guidance

- Listen for `sync` and `change` with `addEventListener`. `onmessage` receives neither.
- On `sync`, and on `change` without `conceptId`, refresh everything the client shows.
- On `change` with `conceptId`, fetch that concept with `GET /v1/concept/id/{conceptId}` and update it. A 404 means it no longer exists.
- If the client shows trees, a change to a concept's parent also changes two parents' children lists. Refresh both.
- Open the stream and load data in either order. Every `sync` triggers a refresh, so the result is correct either way.
- If a refresh starts while another is in flight, discard the older result.
- If nothing arrives for 90 seconds, including heartbeats, treat the connection as dead and reconnect.
- Events are hints. Don't treat an event's contents as the data.

## Versioning

The format is under development. Fields and event types may be added. Clients should ignore what they don't recognise.
