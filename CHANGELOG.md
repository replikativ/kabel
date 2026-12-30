# Change Log

## Unreleased
 - WebSocket logs omit URLs, dropped payloads, close text and exception
   messages. Frame-limit failures retain byte counts. Receive failures
   report the original exception as their cause without copying the frame.
 - New overflow policy for topics whose publications replace each other:
   `:live-overflow :latest` drops a slow subscriber's backlog and keeps the
   newest publication. `:live-window` in `register-topic!` lowers one topic's
   window, so such a subscriber stays close to the present.
 - The ClojureScript WebSocket sender accepts small bursts up to a 64 KiB
   high-water mark before waiting for the socket to drain. This avoids
   100 ms stalls between acknowledgements and interactive messages.
 - The CBOR, Transit and Fressian codecs and the Node client run on
   Clojurific's native Node ES modules, tested in CI against a JVM peer by
   `bin/test-clojurific`. fress 0.4.325 (from 0.4.317) carries the signed
   BigInt fix ES modules need (pkpkpk/fress#9).
 - The ClojureScript compiler and Closure (~25 MB) no longer reach JVM
   consumers: hasch 0.4.105, superv.async 0.3.57 and incognito 0.3.82 dropped
   it from their runtime dependencies, and it is excluded from fress, which
   declares it at run time. fress and transit-cljs stay runtime dependencies,
   so ClojureScript consumers list nothing new. geheimnis 0.2.41 under `:auth`.
 - Dependencies: cheshire 6.2.1 (Jackson 2.17 -> 2.21.8) and transit-clj
   1.2.372 (Jackson 2.22.4) move past Jackson's advisories; boring 0.1.42
   with seq tags off in the CBOR middleware (`:seqs false`): boring 0.1.42
   wraps seqs in a `clojure/seq` tag by default, which peers on 0.1.27 cannot
   decode; with it off, frames are byte-identical to 0.1.27's for every
   sampled message. `:boring/opts` on the registry atom can turn it back on.
   Tyrus 1.22 (still the javax.websocket line), incognito 0.3.73, hasch 0.4.104,
   superv.async 0.3.56, ring-websocket-protocols 1.15.6, geheimnis 0.2.40 and
   jsonista 1.0.2 under `:auth`.
 - http-kit 2.9.0-beta5-replikativ.1: upstream 2.9.0-beta5 (its security
   fixes; pipelined HTTP requests now wait for the previous response to
   drain, and WebSocket reads pause while handlers are more than 1 MiB
   behind) with this distribution's backpressure, permessage-deflate and
   Ring AsyncSocket callbacks kept. Fixes from review: a write failing part
   way completes the frames that reached the socket instead of failing them;
   no frame is sent after the server's Close (`send!` returns false); a
   permessage-deflate payload ending inside a stored block is rejected.
 - Connection disposal now retires its pubsub resources even when a supervisor
   aborts before the input-close handler runs. Reconnecting the same client peer
   no longer leaves subscriptions tied to its old socket. Cleanup is fenced by
   connection identity and subscription generation; an old connection cannot
   remove a replacement subscription.
 - Live publishes are flow-controlled. A burst of live publishes (a bulk
   konserve write relayed by konserve-sync, one frame per key) used to reach
   the receiver at network speed while it applied them one by one; its
   per-topic lane overflowed and the connection was retired, losing the rest.
   Now each connection and topic has a sender queue whose send loop keeps at
   most a window of publications unacknowledged, and the receiver acknowledges
   after applying them, the way the initial handshake already worked. Windows
   are negotiated in the subscribe exchange (`:pubsub/live-grant`,
   `:pubsub/publish-ack`), so peers without them keep working unpaced.
   An overflowing subscriber queue resyncs the subscriber by default
   (`:pubsub/resync`: it resubscribes and the differential handshake catches
   up; optional `PResyncHandshake` for strategies that need a different
   handshake then), escalating to closing the connection after repeated
   resyncs; see "Live flow control" in the README.
   `publish!` now returns `{:ok true :queued n}` instead of `:sent-count`. A
   direct publish no longer waits for the topic's apply serializer, and an
   unsubscribe's drain marker follows every publication queued before it.
 - A live publish that the transport cannot take is no longer lost silently or
   thrown into the publisher. core.async refuses a put once a channel holds
   1024 pending puts, by throwing. The server's fan-out let that abort the
   whole publication for every remaining subscriber and reported it only on a
   result channel nobody reads; the client threw it into its caller (a konserve
   write hook, after the write had committed); forwarding a client's publish
   caught only `Exception`, so the error failed the publishing client's own,
   successful apply and retired its connection. Now the subscriber that cannot
   take the frame is removed and its connection closed, the fan-out continues,
   and a client closes its connection: in each case the peer resubscribes
   instead of carrying on with a gap. The same holds when the topic serializer
   itself has 1024 waiting publishes: every subscriber is closed.
 - `kabel.middleware.handler`: a callback that throws (a frame that does not
   decode or encode) ended its loop silently, leaving a connection that stayed
   open and read or wrote nothing more. The error is now logged and the
   downstream channels closed, so the connection retires.
 - `kabel.remote/invoke` could wait forever for a connection that already
   existed. It checked for the connection and then registered a waiter; a
   connection announced between the two found no waiter to wake. The first
   invoke right after `kabel.peer/connect` races that announcement, and on
   two cores about one call in 300 hung (without `:timeout-ms`, for good).
   The waiter now looks again after registering.
 - Remote invocation now includes `kabel.remote.macro/defn-go-remote` and
   `go-remote`, which register remote bodies and validate their explicit lexical
   captures on Clojure and ClojureScript. The optional
   `kabel.remote.missionary` namespace provides the corresponding Missionary
   macros and channel/task bridges without making Missionary a runtime
   dependency.
 - lint runs as a build gate. It could not before: superv.async's macros take a
   supervisor where a binding vector is expected, so clj-kondo reported every
   loop binding in this repository as unresolved, 64 errors on working code.
   superv.async 0.3.53 exports hooks for them, which are imported here, and the
   one error that remained was real: `kabel.client`'s ClojureScript namespace
   used `<!` without referring it, which compiles only because core.async's
   `go` rewrites the symbol before analysis.
 - An authorization predicate (`:authorize` on `kabel.remote/serve` and on
   the pub/sub middleware) may return a core.async channel instead of a
   boolean; the gate takes the decision from it. A policy that consults
   storage — a permission graph in a database — decides on a thread and hands
   back its channel, keeping that work off the go dispatch pool.
   `kabel.authorize/decision` gives any layer a channel to take from.
 - The idempotent unsubscribe claims its topics in the same state transition
   that reads them. Two callers releasing a topic at the same instant (a
   connection's shutdown and its owner) could each send a wire request; the
   second drain then arrived while a subscription made since was handshaking,
   was routed into its lane and removed it, and the handshake failed with
   "No strategy for snapshot batch". A drain now removes only the
   subscription of the request it belongs to, pinned to the generation that
   request recorded, and a lane ignores a drain for a request this side no
   longer holds.
 - `kabel.remote/register!` states the contract a served function has to
   keep: it runs inside a go block and must not block — a synchronous
   database call there holds one of the dispatch pool's few threads, and a
   handful of them in flight deadlock the process — so blocking work goes on
   `clojure.core.async/thread`, whose channel the function returns.
 - The `:blocking-handlers?` option of `serve`, released for a few hours in
   0.3.131, is gone again before anyone could depend on it: a thread per
   invocation has no bound and stops working under load, and an option that
   makes a blocking handler look fine contradicts the contract above. Nothing
   in the stack used it.
 - `kabel.pubsub/unsubscribe!` is idempotent: a topic whose cancellation is
   already in flight is not asked for again — the caller settles with the
   request in flight — and a topic with no subscription is already done. A
   second unsubscribe used to send a second request the server never
   answers, leaving the caller waiting forever; consumers that release a
   subscription from two places (a connection's shutdown and its owner) no
   longer have to coordinate.
 - **Fix: pub/sub read the decoded frame size from the wrong place.** The CBOR
   codec records `:kabel/encoded-bytes` in the decoded frame's metadata; the
   subscription lifecycle looked for a map key, found nothing, and estimated
   every frame by printing it. Printing is application code: a Datahike index
   head loads children from storage when printed and threw, which killed the
   receive lane, so the batch was never acknowledged and the server retired
   the connection after 30 s. Since 0.3.113 every Datahike client handshake
   over CBOR hung this way. The estimate now reads the metadata, and a failed
   fallback estimate counts as zero instead of taking the lane down. A
   connection retired with handshakes still pending now logs a warning, since
   the subscriber's completion callback will never fire.
 - `kabel.remote/serve` ends quietly when its peer's supervisor aborts instead
   of reporting the abort as an error, returns `:done` next to `:stop!`, and
   answers an invoke that reached the bus without a dialect in the kabel one.
 - **Connection transport boundary.** `client-peer` and `server-peer` accept an
   optional `:transport-middleware` outside serialization, suitable for an
   authenticated Noise upgrade without changing application middleware or
   pub/sub. Every physical connection gets a unique mutable context containing
   initiator/responder role, expected/observed remote address and negotiated
   identity/capability slots; `kabel.transport` preserves it across legacy
   middleware and exposes active connection lifecycle state on the peer.
 - ClojureScript advanced compilation now sees the `superv.async` runtime used
   by `kabel.metrics` macro expansions explicitly, removing undeclared-var
   warnings in downstream optimized builds.
 - **Language-neutral carrier.** `WIRE.md` freezes the uint32-big-endian
   serializer envelope and CBOR profile. The `kabel-protocol` Python alpha
   package implements bounded framing, serializer 14, keyword/set tags, and an
   optional asyncio WebSocket adapter, with a shared JVM/Python known answer.
 - **Remote invocation** (`kabel.remote`). The request/response runtime that
   `is.simm.distributed-scope` built its macros on now lives in kabel:
   `register!`, `serve` with an `:authorize` gate in the `kabel.authorize`
   shape, `invoke`, and a connection middleware that announces the peer. The
   frames are specified in doc/remote-invocation.md; the distributed-scope
   dialect is accepted and answered in kind, so peers upgrade one at a time.
   Results are correlated per request rather than by scanning the bus, a call
   in flight fails with `:kabel.remote/disconnected` when its connection
   closes, `:timeout-ms` bounds a call, and errors travel typed instead of as
   printed strings. Functions receive the principal under `:kabel/principal`
   in their argument map instead of a dynamic binding.
 - **Reconnection** (`kabel.peer/maintain`). A client peer stays connected with
   exponential backoff, reporting `:connecting`, `:connected`, `:disconnected`,
   `:failed` and `:stopped` on its bus as `:kabel.peer/status` and to an
   `:on-status` callback. `peer/status!` publishes such a status for any
   layer, `peer/disconnect!` closes the current connection, and `peer/connect`
   now yields a channel that closes with the connection.
 - **Token refresh and expiry** (`kabel.auth.websocket`). The client's `:token`
   may be a function or an atom, read at every connection so a reconnection
   carries the current token; `refresh-token!` replaces the token on the live
   connection; a JWT with `exp` from such a source is refreshed automatically
   before it expires. The validating side now watches the accepted token's
   `exp` and, by default, closes a connection whose token expired without a
   refresh (`:on-expiry :close`; `:anonymous` and `:ignore` are the
   alternatives). **Behaviour change:** before, an accepted token was never
   re-examined and a connection outlived its expiry indefinitely. `kabel.auth.jwt/claims`
   decodes a token's payload without verifying it, for reading `exp`.
 - **Bounded WebSocket transport.** JVM, JavaScript, http-kit and Jetty paths
   enforce a 5 MiB application-message ceiling; permessage-deflate uses the
   same post-inflation bound. Raw input uses nonblocking admission into a
   1,024-item lane, raw output retains 16 encoded messages, disconnect closes
   both directions, and oversize/overload failures close visibly instead of
   accumulating pending puts.
 - Server writes use Ring `AsyncSocket` completions where available, with one
   write in flight. Jetty provides that contract. Released http-kit 2.8.x does
   not and retains an unbounded internal socket queue, so public deployments
   must use Jetty or the byte-ceiling work in http-kit PR #619 until that lower
   layer ships.
 - **Opt-in transport metrics.** `kabel.metrics/messages` counts logical
   messages by direction and type; `kabel.metrics/wire` counts WebSocket
   application bytes outside the codec; connection/reconnection/disconnection
   and successful pub/sub subscription events share the same dependency-free
   `replikativ.metrics` registry used by the rest of the stack. Labels exclude
   peer ids, URLs, and topics so a deployment cannot accidentally create an
   unbounded series set.
 - **Server IO is no longer tied to http-kit.** `kabel.ring-ws` is written
   against `ring.websocket.protocols`; callers inject `run-server`.
   `kabel.http-kit` and the new `kabel.jetty` supply theirs and return the same
   map, so switching adapters is one line. http-kit remains the default and
   kabel's only declared server dependency; `ring-jetty9-adapter` is provided.
 - This fixes a live race: the old handler used http-kit's `with-channel`,
   deprecated in 2.4.0 as having "potential race conditions" (http-kit#318).
   It hands back a live channel and *then* you attach `on-receive`, so a client
   that sends immediately after the upgrade could have its first message arrive
   before a handler existed. A Ring listener is supplied as part of the upgrade
   response, so no such window exists.
 - Reach for `kabel.jetty` for in-process TLS, HTTP/2, connection caps, idle
   timeouts or metrics. It also negotiates permessage-deflate out of the box,
   which http-kit does not yet (http-kit#617).
 - `org.replikativ.kabel.PerMessageDeflateExtension` offers RFC 7692
   permessage-deflate from kabel's Tyrus JVM client, tested against an
   independent server implementation. That cross-implementation testing found a
   real §7.2.3.6 bug — an empty fragment must be encoded `0x00`, and getting it
   wrong desynchronises the stream — present in *both* implementations.
 - **CBOR wire format** (`kabel.middleware.cbor`, serialization id 14) backed by
   [boring](https://github.com/replikativ/boring). Unlike fressian it runs on
   ClojureScript from the same implementation, and unlike every other option
   here the bytes are an IETF standard that a non-Clojure peer can read with
   its own library.
 - stringref (CBOR tags 25/256) defaults to **off** on this wire. It is a
   schmorp extension most CBOR libraries do not implement, and it buys 0.3% on
   a deflated socket — deflate already finds the repetition stringref encodes.
 - `kabel.middleware.dual` for migrating a live fressian deployment in two
   deploys rather than one flag day: read both formats first, switch writers
   second.
 - `decoding-for` now throws on an unknown serialization id instead of
   returning nil. Every serialization middleware guards its in-branch on a
   match, so a nil fell through all of them and the RAW payload map reached
   application code as though it were a decoded value — silent corruption, and
   exactly what a peer hits when it meets a codec added after it was built.

## 0.2.2
 - move to timbre for logging
 - only readable log messages

## 0.2.1
 - JSON serialization
 - experimental WAMP client
 - update examples
 - bump deps

## 0.2.0
 - use tyrus java web-client
   + fixes stochastic reordering issues with http.async.client
   + android support, should work with clojure on android
 - decouple serialization from IO and provide transit
 - have a baseline serialization to always allow communication
 - minimize dependency footprint

### 0.1.9
    - factor start stop
    - support superv.async

### 0.1.8
    - small bugfixes

### 0.1.7
    - support node on client-side
    - add an aleph http client (server still missing)
    - add a generic callback middleware

### 0.1.5
    - use lightweight slf4j logging

### 0.1.4
    - expose consistent host ip

### 0.1.3
    - do not initialize http-client on compile time
      fixes aot uberjar compilation

### 0.1.2
    - properly close cljs client connection on initial error
    - add :sender peer-id to outgoing messages
    - add :connection url to incoming messages
