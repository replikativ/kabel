(ns kabel.transport
  "Connection-local state and the transport middleware boundary.

  Kabel middleware has always accepted and returned
  `[supervisor peer [in out]]`. That shape remains unchanged. A connection
  context is carried as metadata on the channel pair and `apply-middleware`
  restores that metadata after old middleware returns a fresh pair.

  Transport middleware is the first middleware above a socket and therefore
  sits outside serialization. It sees Kabel's encoded transport envelopes; an
  authenticated transport can consume handshake envelopes, protect encoded
  frames, and publish the authenticated remote identity into the shared
  context before serialization or application middleware observes data."
  (:refer-clojure :exclude [update]))

(defn failure-data
  "Fields safe for a transport diagnostic. A frame, URL, close reason or
  exception may contain application data. Only copy typed transport facts."
  [e]
  (let [{:keys [type bytes max-bytes]} (ex-data e)]
    (cond-> {:reason (case type
                       :kabel/frame-too-large :frame-too-large
                       :kabel/inbound-overloaded :inbound-overloaded
                       :websocket-connection-error :connection
                       :unknown)}
      #?@(:clj [(instance? Throwable e) (assoc :exception (.getName (class e)))])
      (and (= type :kabel/frame-too-large) (nat-int? bytes) (nat-int? max-bytes))
      (assoc :bytes bytes :max-bytes max-bytes))))

(def ^:private context-key ::context)
(def ^:dynamic *connection-context* nil)

(defn new-context
  "Create the mutable state for one physical connection.

  `role` is `:initiator` or `:responder`. `attributes` may add transport facts
  such as `::expected-target` or `::remote-address`. A security middleware may
  later associate `::authenticated-authority` and
  `::negotiated-capabilities`.
  Context ids may be supplied for deterministic tests; normal connections get
  a fresh UUID."
  ([role]
   (new-context role {}))
  ([role attributes]
   {:pre [(#{:initiator :responder} role) (map? attributes)]}
   (atom (merge {::id (random-uuid)
                 ::role role
                 ::initiator? (= role :initiator)
                 ::transport :websocket
                 ::dial-address nil
                 ::expected-target nil
                 ::authenticated-authority nil
                 ::negotiated-capabilities #{}}
                attributes
                ;; Role is a property of the socket endpoint, not peer input.
                {::cleanup {} ::disposed? false
                 ::role role
                 ::initiator? (= role :initiator)}))))

(defn with-context
  "Attach `context`, an atom returned by `new-context`, to a middleware value."
  [[S peer channels] context]
  [S peer (with-meta channels (assoc (meta channels) context-key context))])

(defn connection-context
  "Return the connection context atom attached to a middleware value or its
  `[in out]` channel pair. Returns nil for a legacy value outside a peer
  connection pipeline."
  [connection-or-channels]
  (let [channels (if (and (vector? connection-or-channels)
                          (= 3 (count connection-or-channels)))
                   (nth connection-or-channels 2)
                   connection-or-channels)]
    (or (-> channels meta context-key) *connection-context*)))

(defn apply-middleware
  "Apply middleware while preserving a connection context across legacy
  middleware that returns an unannotated channel pair."
  [middleware connection]
  (let [context (connection-context connection)
        ;; A composed legacy middleware can replace its channel pair between
        ;; inner layers, before this outer adapter can restore metadata.
        result (binding [*connection-context* context]
                 ((or middleware identity) connection))]
    (if context
      (with-context result context)
      result)))

(defn update!
  "Merge authenticated or negotiated facts into this connection's context.
  Accepts either the context atom itself or an annotated middleware value."
  [context-or-connection attributes]
  (let [context (if #?(:clj (instance? clojure.lang.IAtom context-or-connection)
                       :cljs (satisfies? IAtom context-or-connection))
                  context-or-connection
                  (connection-context context-or-connection))]
    (when-not context
      (throw (ex-info "Kabel connection has no context"
                      {:type :kabel.transport/missing-context})))
    (swap! context merge attributes)))

(defn register!
  "Expose an active context on `peer`, keyed by its connection id."
  [peer context]
  (swap! peer assoc-in [:volatile ::connections (::id @context)] context)
  context)

(defn on-close!
  "Register keyed cleanup on a physical connection context. Cleanup runs once
   on disposal, including supervisor abort; late registration runs immediately.
   Capture the context at middleware construction, not from an async callback."
  [context key cleanup]
  (let [[before _] (swap-vals! context
                               #(if (::disposed? %) % (assoc-in % [::cleanup key] cleanup)))]
    (when (::disposed? before) (cleanup (::close-reason before))))
  nil)

(defn dispose!
  "Release connection-owned middleware resources exactly once. Runs every
   callback even if one fails. This never disposes another connection on a peer."
  [context reason]
  (let [[before _] (swap-vals! context #(if (::disposed? %) %
                                            (assoc % ::disposed? true ::close-reason reason ::cleanup {})))]
    (when-not (::disposed? before)
      (let [errors (reduce (fn [errors cleanup]
                             (try (cleanup reason) errors
                                  (catch #?(:clj Throwable :cljs :default) e (conj errors e))))
                           [] (vals (::cleanup before)))]
        (when (seq errors)
          (throw (ex-info "Connection cleanup failed"
                          {:type ::cleanup-failed :count (count errors)} (first errors)))))))
  nil)

(defn unregister!
  "Remove an active context from `peer`."
  [peer context]
  (try
    (dispose! context {:reason :connection-closed})
    (finally
      (swap! peer update-in [:volatile ::connections]
             #(if (identical? context (get % (::id @context)))
                (dissoc % (::id @context)) %))))
  nil)

(defn connections
  "Snapshot of active connection-id -> context-atom for `peer`."
  [peer]
  (get-in @peer [:volatile ::connections] {}))
