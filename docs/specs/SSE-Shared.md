# Shared SSE protocol for oni and annosaurus

Status: proposal, 2026-12-16. It applies to both services. Service-specific details are marked **oni** or **annosaurus**.

Both services push change notifications over Server-Sent Events. Events are hints: they say that something changed, and clients fetch the data from the REST API. One client library should work against either service. Only the meaning of `dataType` and the id fields differs.

## Endpoint

- `GET /{contextPath}/events`, normally `/v1/events`. The path is fixed, not configurable.
- Response headers:
  - `Content-Type: text/event-stream`
  - `Cache-Control: no-cache`
  - `Content-Encoding: identity` (opts out of Vert.x's global compression, which would buffer events)
  - `X-Accel-Buffering: no` (stops nginx and similar proxies from buffering)
  - Don't send `Connection: keep-alive`. It is meaningless on HTTP/2.
- Register it as a plain Vert.x route, not through Tapir.
- Auth: both services require a JWT (`JwtAuthHandler`, the same in both). The token comes from `Authorization: Bearer` or `?token=` (`EventSource` can't set headers); the header wins when both are sent. A missing or invalid token gets `401` with `WWW-Authenticate: Bearer` and the service's usual error JSON, before the stream opens. `token` values are redacted from every logged URI.
  - **annosaurus:** any token its JWT service accepts, as for the rest of its API.
  - **oni:** any token its JWT service accepts: one from the API key (`POST /v1/auth`) or from a user login (`POST /v1/auth/login`).

## Connection lifecycle

1. Send `retry: 3000\n\n`.
2. Register the client with the broadcaster.
3. Send `event: sync`. Registering before the sync means no change can fall between the sync and the first event.
4. Stream `created`, `updated`, `deleted` and `reload` events.
5. Every `keepalive` interval, the instance's single heartbeat sends the comment `: ping\n\n` (see Heartbeat).
6. When a client can't keep up (`writeQueueFull`), drop it: release its subscription and close its connection (see Delivery). Never silently skip an event for one client. The client reconnects and gets a new `sync`.

There are no event ids and no replay. `sync` is the only catch-up.

## Events

Every event has a `data:` line, even when it is `{}`, because `EventSource` won't dispatch an event without one.

### `sync`

```
event: sync
data: {}
```

Sent once per connection. The client refreshes everything it shows.

### `created`, `updated`, `deleted`

One record changed. The event name is the action in lower case. The payload also carries the action, unchanged, so a message means the same thing on SSE as on NATS.

```
event: updated
data: {"action":"...","dataType":"...", ...id fields}
```

| Field | Required | Notes |
|---|---|---|
| `action` | yes | The same action as the event name, in UpperCamelCase: `Created`, `Updated` or `Deleted`, in both services. Clients should key on the event name |
| `dataType` | yes | Service-specific (see below). Clients ignore types they don't know |
| id fields | yes | **annosaurus:** `uuid` (the `CrudMessage` shape, shared with NATS). **oni:** `recordId`, plus `conceptId` (see below) |

- **annosaurus `dataType`:** `Association`, `AncillaryData`, `ImagedMoment`, `ImageReference`, `Observation`, `VideoReferenceInfo`.
- **oni `dataType`:** `Concept`, `ConceptMetadata`, `ConceptName`, `Media`, `LinkRealization`, `LinkTemplate`, `Reference`, `History`, in UpperCamelCase like annosaurus's. User accounts and preferences are never sent.
- **oni `conceptId`:** the owning concept. It is required whenever the owner is known, including for deletes (see the oni checklist). It is absent only for `Reference`, which many concepts share. An event without `conceptId` means "refresh whatever of this `dataType` you show". It never means "refresh everything"; that is what `reload` is for.
- **oni `conceptName`:** dropped. It can be stale, and clients should key on `conceptId`.

### `reload`

Many records changed, or the server can't say which. The client reloads everything inside the scope given. An empty payload means reload everything.

```
event: reload
data: {}
```

- **annosaurus:** the `BulkCrudMessage` JSON (`action`, `dataType`, `count`, and optionally `videoReferenceUuid`, `oldConcept`, `newConcept`, `uuids`).
- **oni:** `{}`, or for a bulk rename of one type (`toconcept/rename`), `action` and `dataType` (e.g. `{"action":"Updated","dataType":"LinkRealization"}`).

The server sends `reload` with `{}` in these cases:

- The outgoing queue overflowed (see Delivery).
- The NATS subscription was established or restored (jnats `RESUBSCRIBED`), because changes published while this instance wasn't subscribed are lost. That includes the first subscription: the connection is made in the background, so an instance that started while NATS was down may already have clients and cached data.
- An admin cleared the cache (**oni:** `POST /v1/cache/clear`).

### Heartbeat

`: ping` every `keepalive`. Clients ignore it. A client that receives nothing for 3 × keepalive treats the connection as dead.

Required: each instance has **one** heartbeat that sends the ping to every client, through the same fan-out as events. Don't use a timer per connection. A single heartbeat costs the same however many clients are connected. Going through the same fan-out means a ping can't be written in the middle of an event. It also means a stalled client is detected by its full write queue even when no changes are happening.

## Delivery

- Only committed changes are published (a post-commit listener). Rolled-back work publishes nothing.
- Publishing never blocks the committing thread. Events go into one bounded queue of 1000 per instance, and a single broadcaster thread fans them out.
- Events that arrive together and are identical are sent once. Order is preserved.
- If the queue overflows, the broadcaster drains it and sends one `reload {}`. Events queued after that are delivered normally.
- If no clients are connected, nothing is queued and no work is done.
- **Threading:** every write to a client, including `sync` and `: ping`, runs on that client's Vert.x context. Capture `vertx.getOrCreateContext()` when the client connects and use `context.runOnContext`. Check `writeQueueFull` inside that callback too. Don't call `runOnContext` once per event: it returns as soon as the task is queued, so a busy or blocked event loop would collect tasks with no limit, bypassing the bounded queue. Instead, give each client a bounded pending queue (1000) and at most one scheduled drain task. Check for overflow before queuing, on the broadcaster thread. If more than 1000 events are waiting, drop the client as below.
- **Dropping a slow client:** when `writeQueueFull` is true, stop writing to the client. Release its subscription or registration **straight away**, then close the connection with `ctx.request().connection().close()`. Don't use `response.reset()`, and don't wait for the end handler. In Vert.x 5, a client that has stopped reading blocks the close: `reset()`, `close()` and `shutdown(timeout)` all wait to flush pending writes, so the connection doesn't close and the end handler doesn't run. A client released only from the end handler would stay subscribed for as long as it stalled. Releasing it directly bounds that.
- **Testing a slow client:** use a raw socket that sends the GET and then never reads. A paused Vert.x `HttpClientResponse` keeps reading the socket, so it never fills the server's write queue. A test that floods it only passes because the burst overwhelms every client.
- **Cleanup:** for normal disconnects, also release the client from `ctx.addEndHandler`, not `response.closeHandler`. The latter holds only one handler and replaces any set earlier. Make the release run only once, so dropping a client and its end handler don't both run it.
- **Multi-instance:** with NATS enabled, each instance forwards its own changes and republishes changes from other instances to its SSE clients. Events received from NATS are never sent back out to NATS: they arrive on a separate stream from the instance's own changes. Both services use the same `Nats` class (see NATS below).

## NATS

Both services use the same `Nats[A]` class (`etc/nats/Nats.scala`), copied between the repos. Only its companion `autowire` and a small `NatsProtocol[A]` differ: the origin header name, the JSON encoding, and the reload message.

- One connection, used to publish and to subscribe. It's made on a background thread, so the service starts, and queues its messages, while NATS is down. jnats then reconnects forever (`maxReconnects(-1)`) and restores the subscription.
- Messages to publish go on a bounded queue (10,000) and are published from one daemon thread. Identical messages queued together are published once. When the queue is full, the newest message is dropped and the drop is logged.
- Each message carries the instance's id in an origin header: **annosaurus** `Annosaurus-Origin`, **oni** `Oni-Origin`. Messages with this instance's id are skipped. Messages without the header, such as those from an older version, are treated as another instance's. Headers need NATS server 2.2 or later; without them the instance publishes but receives nothing.
- Other instances' messages are emitted on a remote stream. It's never fed back into what is published, and it's never completed on close, so it can be shared.
- Each time the subscription is established or restored, the remote stream gets the reload-everything message (see `reload`). Exactly one: when the server was down at startup, jnats also reports `RESUBSCRIBED` for the first connection, so a `RESUBSCRIBED` only counts if jnats' reconnect count has risen since the instance subscribed.

## Configuration

Both services use the same block:

```hocon
messaging {
  sse {
    enable = true
    enable = ${?MESSAGING_SSE_ENABLE}
    keepalive = 30 seconds          # read with getDuration; a bare number such as 30000 means ms
    keepalive = ${?MESSAGING_SSE_KEEPALIVE}
  }
}
```

When `enable` is false, the route is not registered and the endpoint returns 404.

## Client guidance

- Use `addEventListener` for `sync`, `created`, `updated`, `deleted`, and `reload`. `onmessage` receives none of them.
- On `sync` or `reload {}`, refresh everything. On a scoped `reload`, refresh that scope. On `created` or `updated`, refresh the one item. On `deleted`, remove it.
- If a refresh starts while another is running, discard the older result.
- Ignore unknown event types, unknown fields, and unknown `dataType` values.

## Shared code

Both services use the same SSE classes in `etc/sse`, copied between the repos: `SSE` (the Vert.x handler: headers, `retry` and `sync`, the per-connection queue, dropping slow clients), `SseBroadcaster` (the bounded queue, batching, fan-out and heartbeat) and `SseConfig`. `SseObservable` is shared too, except its `apply`, which turns the service's own messages into frames. `JwtAuthHandler` (`etc/jwt`), which guards the route, is copied the same way. A change to any of them is made in both repos.

## Implementation checklist

### oni (PR #35)

In progress on local branch `sse-shared-spec` (PR #35 plus these changes).

- [x] Move the config to `messaging.sse.{enable, keepalive}` and drop `sse.path`.
- [x] Write on the client's Vert.x context with `runOnContext` (in `VertxSseClient`), through a bounded pending queue per client with one drain task, as Delivery describes. Keep the broadcaster thread and the bounded queue.
- [x] Use `ctx.addEndHandler` instead of `response.closeHandler`.
- [x] Name each event after its action, lower case (`created`, `updated`, `deleted`), instead of `change`.
- [x] Replace the "`change` without `conceptId`" convention with `event: reload`: `data: {}` for overflow, NATS reconnect and cache clear; scoped by `action` and `dataType` for bulk renames.
- [x] Use annosaurus's `SSE`, `SseBroadcaster`, `SseConfig` and the general part of `SseObservable`, copied. Only `SseObservable.apply` (`ChangeEvent` to frame) is oni's. Replaces `SseRoutes`, `VertxSseClient`, oni's `SseBroadcaster` and the Vert.x heartbeat timer.
- [x] Find the owning `conceptId` at commit time instead of with a DB read afterwards. `CommitNotifier` receives the entity instance even on delete, so read the owner's id from the entity graph. Reading an id from a Hibernate proxy doesn't initialize it, but check this for every owned type. Carry the id on `ChangeEvent` (and in `NatsMessage`, so remote events have it too). This removes `ConceptChangeResolver`, the DB read per event, and the refresh-everything on every delete.
- [x] Drop `conceptName`.
- [x] Drop slow clients as Delivery describes. `VertxSseClient.write` calls `response.reset()` and throws, and the broadcaster then removes the client. The removal is right, but the stalled connection may never close. If that client starts reading again, it would get no more events and no `sync`, so it would silently go stale. Close the connection instead: pass the request, or its connection, to `VertxSseClient`. Test it with a raw socket that never reads. Found while doing it: because the PR wrote from the broadcaster thread, `writeQueueFull` reported full under any burst, so it also dropped clients that were reading.
- [x] One heartbeat per instance. The PR already does this: one Vert.x timer calls `broadcaster.heartbeat()`, which writes to every client. Keep it when changing the writes to `runOnContext`.
- [x] Use the shared `Nats` class: one connection, origin header instead of a `source` field, and other instances' changes on their own stream (`EventBus.RemoteRxSubject`). Replaces `NatsPublisher`, `NatsSubscriber`, `NatsBridge` and `NatsClient`.
- [x] Move the `netty-resolver-dns-native-macos` test dependency to its own PR, and don't let it `sys.error` on an unknown Mac architecture. (Branch `build/netty-dns-macos`.)
- [x] Read a deleted record's owning `conceptId` when it is removed (Hibernate's `DELETE` event, which also fires for cascades and orphan removal), not when the delete commits. By then `KeyNullifier`'s `@PostRemove` has set every deleted entity's id to null, so deleting a branch lost the `conceptId` of the concepts and of every cascaded record. A pre-delete listener is not early enough: the metadata (a to-one cascade) is deleted after its concept. Tested by deleting a multi-level branch.
- [x] Send `action` and `dataType` in UpperCamelCase (`Created`, `ConceptName`), like annosaurus, on SSE and NATS. NATS messages are read in either spelling, so older instances keep working during a rolling deploy.
- [x] Require a JWT on `/events` with annosaurus's `JwtAuthHandler`, copied (see Endpoint). Any token Oni's JWT service accepts, from the API key or a user login. URIs logged by `Main` (the request log and the 500 handler) are redacted.

### annosaurus

Done: the SSE items were merged from `feature/sse-shared-spec` (PR #56); the shared `Nats` class is on `feature/shared-nats`.

- [x] Send `retry: 3000`, register the client, then send `event: sync` with `data: {}`. This replaces `: connected`.
- [x] When `writeQueueFull`, release the client's subscription and close its connection, as Delivery describes, instead of skipping the event and logging at DEBUG.
- [x] Bound the queue between the publisher and clients (1000). On overflow send `reload {}`. (`SseBroadcaster`)
- [x] Send `reload {}` when the NATS connection is re-established. (On jnats `RESUBSCRIBED`, and after `Nats`'s own reconnect. Not on the first connection.)
- [x] Adopt the shared `Nats` class from oni: background connect, reconnect forever (no manual reconnect loop), bounded de-duplicated queue, reload on the first subscription too, and don't complete `remote` on close. Before, `Nats.autowire` returned `None` for good if NATS was down at startup. (Branch `feature/shared-nats`.)
- [x] Add `X-Accel-Buffering: no` and drop `Connection: keep-alive`.
- [x] Read `messaging.sse.keepalive` with `getDuration`. Existing values like `30000` keep working.
- [x] Use one heartbeat per instance, sent through the broadcaster, instead of a Vert.x timer per connection.
