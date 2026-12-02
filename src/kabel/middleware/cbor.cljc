(ns kabel.middleware.cbor
  "CBOR serialization middleware for kabel, implemented with org.replikativ/boring.

  Named for the FORMAT, like `kabel.middleware.fressian` and
  `kabel.middleware.transit`: what goes on the wire is CBOR, and which library
  writes it is an implementation detail a peer never sees.

  Frame id **14**, strictly additive to `:fressian` 13 — see
  `kabel.binary.table`.

  Shaped on `kabel.middleware.fressian`, with the same arities so a swap is
  mechanical. Three things genuinely differ, and none of them are accidents:

  **One registry, not two handler maps.** boring's registry is a single
  immutable value carrying both directions, so there is no read/write split and
  no `associative-lookup`/`inheritance-lookup` plumbing. The fressian module
  needs eight reader conditionals for its two platforms; this one needs a
  single conditional in the ns form, for `go-try`, and none in the body — that
  is the concrete form of \"one codec instead of fressian-JVM plus fress-CLJS\".

  **Write handlers are accepted and ignored.** boring emits a record's type
  name natively via CBOR tag 27 — the problem incognito exists to work around
  for fressian — so nothing needs teaching on the way out. They are accepted
  rather than rejected because konserve's clj-cbor serializer REJECTED handlers,
  and that is exactly why it was unusable for anything but plain data.

  **Incognito read handlers fold straight in.** incognito keys them by
  `(-> r type pr-str normalize-ns symbol)` — the type name with `/` → `.` and
  `-` → `_` — which is precisely boring's own record wire name. So the bridge is
  a rename, not a translation.

  ## Rollout

  A peer that does not know id 14 does not decode it as CBOR; since
  `kabel.binary.table/decoding-for` was made strict it fails loudly rather than
  handing the raw payload to application code, but it still cannot read the
  frame. Migrating a deployment that cannot upgrade both ends at once therefore
  needs the dual-format composition in `kabel.middleware.dual`.

  That composition lives in its own namespace ON PURPOSE. Putting it here made
  this namespace require `kabel.middleware.fressian`, which drags fressian --
  and on ClojureScript the whole of `fress` -- into the bundle of every consumer
  that only ever wanted CBOR. A codec namespace should cost what its codec
  costs."
  (:require [boring.core :as boring]
            [clojure.string :as str]
            [kabel.middleware.handler :refer [handler]]
            #?(:clj [superv.async :refer [go-try]]))
  #?(:cljs (:require-macros [superv.async :refer [go-try]]
                            [clojure.core.async :refer [go]])))

(def ^:const serialization-key :cbor)

(defn- encoded-frame-bytes
  "Exact WebSocket application bytes for Kabel's binary CBOR frame."
  [payload]
  (+ 4 #?(:clj (alength ^bytes payload)
          :cljs (.-byteLength payload))))

(defn- boring-wire-name
  "incognito's munged key as boring >= 0.1.11 spells it, or nil if it is already
  in that form.

  `my_ns.core.MyRecord` -> `my-ns.core/MyRecord`: the LAST dot becomes the
  namespace/name separator, and underscores in the namespace part become
  hyphens. A key already containing `/` is left alone -- it is either boring's
  own spelling or a hand-picked name, and neither wants munging.

  incognito keys its handlers by `(-> r type pr-str normalize-ns symbol)`, which
  USED to be exactly boring's wire name for a record, so folding them in was a
  straight rename. boring changed the spelling in 0.1.11 and this middleware was
  pinned to 0.1.6, so it never saw the change: a registered record decoded to an
  inert `UnknownRecord` carrying the right name and fields, and the caller's
  constructor was never reached. `konserve.serializers` carries the same bridge
  for the same reason."
  [k]
  (let [s (str k)]
    (when-not (str/includes? s "/")
      (let [i (str/last-index-of s ".")]
        (when (and i (pos? i))
          (str (str/replace (subs s 0 i) "_" "-")
               "/" (subs s (inc i))))))))

(defn record-registry
  "Fold incognito-style record handlers into `registry`. Returns a NEW registry.

  Only the READ direction needs anything: boring carries the type name on the
  wire itself, and an unregistered record still decodes to an inert value with
  the same name and fields rather than being lost.

  EACH HANDLER IS REGISTERED UNDER BOTH SPELLINGS -- incognito's own key and
  boring's wire name where they differ -- so a peer running either side of the
  0.1.11 rename is understood. Registering the original key second would be
  wrong only if the two collided, and they cannot: boring's form contains a
  slash and incognito's never does."
  [registry handlers]
  (if (seq handlers)
    (reduce-kv (fn [reg tag ctor]
                 (let [k (str tag)
                       reg (if-let [wire (boring-wire-name k)]
                             (boring/register-record reg wire ctor)
                             reg)]
                   (boring/register-record reg k ctor)))
               registry handlers)
    registry))

(defn- registry-cache
  "Memoise `record-registry` against the handler atom's current value.

  `TagRegistry.withRecord` copies the whole backing map, so folding N handlers
  on every frame would be N map copies per message. Handler atoms change at
  most a handful of times in a connection's life, so an `identical?` check on
  the deref'd persistent map is both exact and free."
  []
  (atom {:base ::none :src ::none :reg nil}))

(defn- registry-for [cache base handlers-atom]
  (let [h (if handlers-atom @handlers-atom {})
        c @cache]
    ;; Keyed on BOTH the base registry and the handler map. Keying on the
    ;; handlers alone meant that registering a new tag into `registry-atom`
    ;; took effect for encoding immediately -- the write side derefs it per
    ;; frame -- while decoding kept serving the registry cached before the
    ;; change, for the life of the connection. Values written with the new tag
    ;; then came back inert or failed to decode, in one direction only.
    (if (and (identical? (:base c) base) (identical? (:src c) h))
      (:reg c)
      (:reg (reset! cache {:base base :src h :reg (record-registry base h)})))))

(defn cbor
  "Serialize all incoming and outgoing values as CBOR via boring.

  Arities mirror `kabel.middleware.fressian/fressian`:

    (cbor peer-config)
    (cbor registry-atom ignored-write-handlers peer-config)
    (cbor registry-atom ignored-write-handlers
          incognito-read-atom incognito-write-atom peer-config)

  `registry-atom` holds a boring registry VALUE (see `boring.core/tag-registry`,
  `register-tag`, `register-record`) used for both directions. The
  write-handlers argument is accepted and ignored — see the ns docstring.

  ## stringref is OFF by default here

  boring's own default enables stringref (tags 25/256), a schmorp extension
  that Python's cbor2 implements but cbor-x, fxamacker/cbor and ciborium do
  NOT. With it on, a JavaScript peer using cbor-x cannot read our frames at
  all; with it off, cbor-x reads them natively -- sets arrive as real JS Sets --
  and keywords need a two-line `addExtension` for tag 39.

  It costs nothing to turn off. Measured over 500 kabel-sized messages with
  permessage-deflate active, which is the deployed configuration:

      stringref ON    95 624 raw -> 10 816 deflated
      stringref OFF   94 124 raw -> 10 787 deflated   (-0.3%)

  Off is SMALLER, because stringref's back-references are less compressible
  than the repeated strings deflate would have deduplicated anyway. A wire is
  the one place where the extension has a cost and no benefit, so the default
  here differs from boring's own.

  ## seq tags are OFF by default here

  boring 0.1.42 (unlike 0.1.27) writes a seq (list, lazy seq, range) inside a
  `clojure/seq` tag by default, so it decodes as a seq rather than a vector.
  Peers on boring 0.1.27 (kabel 0.3.144 and earlier) cannot read that: a seq
  with metadata fails to decode, and a plain one arrives as an unknown record.
  With `:seqs false` every frame is byte-identical to what 0.1.27 wrote (seqs
  arrive as vectors, as they always have), so mixed versions keep talking.

  `opts` may be supplied via the registry atom's metadata under `:boring/opts`;
  they are boring encode options and override this. Deliberately NOT defaulted:

  - `:canonical` must never be used on a wire — it does not preserve float
    width.
  - `:shapes` is off, because it is a per-message table that only helps
    homogeneous ARRAYS of maps; on nested or scattered maps it measures +0.0%.
    Turning it on globally would be cargo cult."
  ([peer-config]
   (cbor (atom (boring/tag-registry)) (atom {}) (atom {}) (atom {}) peer-config))
  ([registry-atom ignored-write-handlers peer-config]
   (cbor registry-atom ignored-write-handlers (atom {}) (atom {}) peer-config))
  ([registry-atom _ignored-write-handlers
    incognito-read-handlers-atom _incognito-write-handlers-atom
    [S peer [in out]]]
   (let [cache (registry-cache)
         opts (merge {:stringref false :seqs false} (:boring/opts (meta registry-atom)))]
     (handler
      ;; Deserialize incoming
      #(go-try S
               (let [{:keys [kabel/serialization kabel/payload]} %]
                 (if (= serialization serialization-key)
                   (let [reg (registry-for cache @registry-atom
                                           incognito-read-handlers-atom)
                         v (boring/decode payload (assoc (dissoc opts :stringref :seqs) :registry reg))
                         frame-metadata (dissoc % :kabel/serialization
                                                :kabel/payload)]
                     ;; Merge message metadata (:host and friends) back on, the
                     ;; same contract the fressian middleware has. The exact
                     ;; encoded size is Clojure metadata: consumers can bound
                     ;; decoded queues without re-encoding or accidentally
                     ;; relaying a local accounting field.
                     (if (map? v)
                       (let [decoded (merge v frame-metadata)]
                         (with-meta decoded
                           (assoc (meta decoded) :kabel/encoded-bytes
                                  (encoded-frame-bytes payload))))
                       v))
                   %)))

      ;; Serialize outgoing
      #(go-try S
               (if (:kabel/serialization %)   ; already serialized upstream
                 %
                 {:kabel/serialization serialization-key
                  :kabel/payload (boring/encode
                                  %
                                  (assoc opts :registry @registry-atom))}))

      [S peer [in out]]))))
