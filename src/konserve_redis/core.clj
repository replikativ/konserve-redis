(ns konserve-redis.core
  "Redis based konserve backend."
  (:require [clojure.core.async :refer [go]]
            [clojure.string :as str]
            [konserve.impl.defaults :refer [absent connect-default-store normalize-store-config]]
            [konserve.impl.storage-layout :refer [PBackingStore PBackingBlob PBackingLock
                                                  PMultiWriteBackingStore PMultiReadBackingStore
                                                  PKeyPageBackingStore PBatchDeleteBackingStore
                                                  PConditionalDeleteBackingStore
                                                  PReadMissSafe store-key-not-found-ex
                                                  -delete-store header-size]]
            [konserve.protocols :refer [PConditionalWrite PSelfConditionalWrite]]
            [konserve.secret :as secret]
            [konserve.utils :refer [async+sync *default-sync-translation*]]
            [konserve.store :as store]
            [superv.async :refer [go-try- <?-]]
            [replikativ.logging :as log]
            [taoensso.carmine :as car :refer [wcar]]
            [taoensso.carmine.connections :as conns])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable]
           [java.net URI]
           [java.nio ByteBuffer]
           [java.util Arrays]))

#_(set! *warn-on-reflection* 1)

(def ^:const output-stream-buffer-size (* 1024 1024))

(deftype ^:private AuthenticatedPool [^Closeable pool setup]
  ;; Carmine memoizes its input spec and keys pooled connections by its processed
  ;; spec. Add the setup function only at checkout so its identity scopes the
  ;; pooled connections without putting credentials in the spec cache.
  conns/IConnectionPool
  (get-conn [_ spec]
    (try
      (conns/get-conn pool (-> spec
                               (dissoc :db)
                               (assoc ::db (:db spec) :conn-setup-fn setup)))
      (catch Exception _
        (throw (ex-info "Could not open Redis connection." {:type ::connect-failed})))))
  (release-conn [_ conn] (conns/release-conn pool conn))
  (release-conn [_ conn error] (conns/release-conn pool conn error))
  Closeable
  (close [_] (.close pool)))

(defn- authenticate [username password]
  (fn [{:keys [spec]}]
    (let [replies (try
                    (let [username (secret/reveal username)
                          password (secret/reveal password)]
                      (car/with-replies :as-pipeline
                        (if username
                          (car/auth username password)
                          (car/auth password))
                        (when-let [db (::db spec)]
                          (car/select (str db)))))
                    (catch Exception e [e]))]
      ;; A server reply can contain credentials. The pool may log setup failures.
      (when (some #(instance? Exception %) replies)
        (throw (ex-info "Redis authentication or database selection failed."
                        {:type ::connection-setup-failed}))))))

(defn- uri-userinfo? [uri]
  (and (or (string? uri) (instance? URI uri))
       (re-find #"(?i)^(?:[a-z][a-z0-9+.-]*:)?//[^/?#]*@" (str uri))))

(defn redis-client
  [{:keys [pool ssl-fn uri password]}]
  (try
    (let [uri (cond
                (uri-userinfo? uri) (secret/secret (str uri))
                (instance? URI uri) (str uri)
                :else uri)
          {:keys [uri password] :as config} (store/wrap-credentials {:uri uri :password password})
          ^URI address (some-> (secret/reveal uri) URI.)
          [username uri-password] (some-> address .getUserInfo (str/split #":" 2))
          password-value (or (secret/reveal password) (not-empty uri-password))
          ;; Keep URI options that Carmine uses. Its own URI parser would put
          ;; userinfo in both the spec cache and the connection pool key.
          port (when address (.getPort address))
          db (when-let [[_ db] (some->> address .getPath (re-matches #"/(\d+)$"))]
               (Integer/parseInt db))
          ssl-fn (if (= ssl-fn :none)
                   (when (some-> address .getScheme str/lower-case #{"rediss" "https"})
                     :default)
                   (or ssl-fn :default))
          spec (cond-> {}
                 address (assoc :host (.getHost address))
                 (and port (pos? port)) (assoc :port port)
                 (and db (pos? db)) (assoc :db db)
                 ssl-fn (assoc :ssl-fn ssl-fn))
          borrowed? (satisfies? conns/IConnectionPool pool)
          pool (if (instance? AuthenticatedPool pool) (.-pool ^AuthenticatedPool pool) pool)
          pool (if (= pool :none) :none (car/connection-pool (or pool {})))
          credentials (into {} (filter (comp secret/credential? val)) config)]
      (cond-> {:spec spec
               :pool (if password-value
                       (AuthenticatedPool. (if (= pool :none) (conns/conn-pool :none) pool)
                                           (authenticate (some-> username not-empty secret/secret)
                                                         (secret/secret password-value)))
                       pool)}
        borrowed? (assoc ::borrowed-pool? true)
        (seq credentials) (assoc ::credentials credentials)))
    (catch Exception _
      ;; URI parsing errors can include the full input, even as a cause.
      (throw (ex-info "Could not configure Redis connection."
                      {:type ::connection-configuration-failed})))))

(defn- close-owned-client [{:keys [pool] :as client}]
  (when (and (not (::borrowed-pool? client)) (instance? Closeable pool))
    (.close ^Closeable pool)))

(defn put-object [client ^String key ^bytes bytes]
  (wcar client (car/set key bytes)))

(defn get-object [client key]
  (wcar client (car/get key)))

(def ^:private cas-script
  "Compare-and-set on a whole blob, evaluated by Redis.

   `EVAL` runs atomically — Redis executes a script to completion before serving
   anything else — so the comparison and the write are one step against every
   client, which is what makes this backing's guarantee `:global`. It is also one
   round trip, where WATCH/MULTI would need three and connection affinity that
   `wcar` does not give us across konserve's separate read and write calls.

   The comparison is on the EXACT bytes we read, not on a digest of them. A digest
   would keep the payload small (`redis.sha1hex` is available), but a collision
   here is a stale write silently passing its fence, and this is not the place to
   trade correctness for bandwidth. Fencing is for mutable pointers, of which a
   store has a handful.

   ARGV[1] is the marker for `must not exist`; anything else is the expected value."
  "local cur = redis.call('GET', KEYS[1])
   if ARGV[1] == ARGV[3] then
     if cur then return 0 end
   elseif cur ~= ARGV[1] then
     return 0
   end
   redis.call('SET', KEYS[1], ARGV[2])
   return 1")

(def ^:private absent-marker
  "Sentinel for ARGV[1] meaning THE KEY MUST NOT EXIST. A byte string no stored
   blob can equal: konserve blobs always begin with a header."
  "konserve-redis/absent")

(defn put-object-conditional
  "SET `key` to `bytes` only if it currently holds `expected` — or, when `expected`
   is `::absent`, only if it holds nothing. True on success, false on conflict."
  [client ^String key ^bytes bytes expected]
  (let [argv (if (= ::absent expected)
               [absent-marker bytes absent-marker]
               [expected bytes absent-marker])]
    (= 1 (wcar client (apply car/eval cas-script 1 key argv)))))

(def ^:private conditional-delete-script
  "Delete the key only while its blob still starts with ARGV[1]. Returns 1 when
   it was deleted, 0 when it holds another blob and -1 when it is gone. Atomic for
   the same reason as `cas-script`."
  "if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end
   if redis.call('GETRANGE', KEYS[1], 0, #ARGV[1] - 1) ~= ARGV[1] then return 0 end
   return redis.call('DEL', KEYS[1])")

(defn- header-and-meta
  "The start of a blob, up to the value. It contains the revision, which every
   write mints anew, so it identifies the blob without sending the value back."
  ^bytes [^bytes blob]
  (Arrays/copyOf blob (int (+ header-size (.getInt (ByteBuffer/wrap blob) 4)))))

(defn delete-object-conditional
  "DEL `key` only if it still holds the blob `expected`. Returns `:deleted`,
   `:changed` or `:absent`."
  [client ^String key ^bytes expected]
  (case (long (wcar client (car/eval conditional-delete-script 1 key (header-and-meta expected))))
    1  :deleted
    0  :changed
    -1 :absent))

(defn exists? [client key]
  (pos? (wcar client (car/exists key))))

(defn list-objects
  [client]
  (wcar client (car/keys "*")))

(defn copy [client source-key destination-key]
  ;; TODO figure out how to use car/copy
  (let [val (wcar client (car/get source-key))]
    (wcar client
          (car/set destination-key val)
          (car/del source-key))))

(defn delete [client key]
  (wcar client (car/del key)))

(def ^:const store-marker-key ".konserve-store-metadata")

(defn scan-step
  "One SCAN step from `cursor` (a Redis cursor string, \"0\" to start).
   Returns [next-cursor keys]; next-cursor \"0\" means the iteration is complete.
   COUNT is only a hint: Redis may return more keys, fewer, or none."
  [client cursor count]
  (let [[next-cursor ks] (wcar client (car/scan cursor "COUNT" count))]
    [(str next-cursor) (vec ks)]))

(defn key-page
  "At most `limit` physical keys, and the cursor to continue from (nil at the end).

   The cursor is the EDN value [scan-cursor pending-keys]. SCAN may return more
   keys than its COUNT hint, so the surplus is carried in `pending-keys` and
   emitted by a later page rather than dropped. `scan-cursor` is nil once Redis
   has completed its iteration (returned \"0\"); the page cursor is nil once that
   has happened and nothing is pending. At most one SCAN round trip per page, and
   none while the carried surplus fills a page by itself; empty nonterminal pages
   are possible.

   SCAN guarantees that every key present for the whole iteration is returned at
   least once, not exactly once: a key can occur on more than one page (e.g.
   across a rehash). The marker key is excluded, as in `-keys`."
  [client cursor limit]
  (let [[scan-cursor pending] (or cursor ["0" []])
        pending (vec pending)
        [scan-cursor pending]
        (if (and scan-cursor (< (count pending) limit))
          (let [[next-cursor ks] (scan-step client scan-cursor (- limit (count pending)))]
            [(when-not (= "0" next-cursor) next-cursor)
             (into pending
                   (comp (remove #{store-marker-key})
                         (remove (set pending)))
                   (distinct ks))])
          [scan-cursor pending])
        ;; Copied out, not `subvec`: a SubVector pins its whole backing vector,
        ;; so a carry threaded through many pages would retain every key
        ;; already emitted.
        page (into [] (take limit) pending)
        rest-pending (into [] (drop (count page)) pending)]
    {:keys page
     :cursor (when (or scan-cursor (seq rest-pending))
               [scan-cursor rest-pending])}))

(def ^:const batch-delete-chunk
  "Keys per DEL command in a batch deletion."
  1000)

(defn batch-delete
  "Delete `store-keys` with one DEL per chunk of `batch-delete-chunk` keys.
   Returns {:deleted #{...} :failed {key exception}}. A missing key counts as
   deleted. A chunk whose command fails is reported in `:failed`, with the
   exception as diagnostic, and the remaining chunks still run."
  ([client store-keys] (batch-delete client store-keys batch-delete-chunk))
  ([client store-keys chunk-size]
   (reduce (fn [acc chunk]
             (try
               (wcar client (apply car/del chunk))
               (update acc :deleted into chunk)
               (catch Exception e
                 (update acc :failed into (map (fn [k] [k e])) chunk))))
           {:deleted #{} :failed {}}
           (partition-all chunk-size (distinct store-keys)))))

(defn mget-objects
  "Fetch multiple keys in a single MGET call.
   Returns values in the same order as the input keys.
   Missing keys return nil in their position."
  [client keys]
  (when (seq keys)
    (wcar client (apply car/mget keys))))

(defn mdelete
  "Delete multiple keys in a single DEL call.
   Returns the number of keys deleted."
  [client keys]
  (when (seq keys)
    (wcar client (apply car/del keys))))

(extend-protocol PBackingLock
  Boolean
  (-release [_ env]
    (if (:sync? env) nil (go-try- nil))))

(defrecord RedisBlob [store key data fetched-object]
  PBackingBlob
  (-sync [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (let [{:keys [header meta value]} @data
                               baos (ByteArrayOutputStream. output-stream-buffer-size)
                               expected-revision (:expected-revision env)]
                           (if (and header meta value)
                             (do
                               (.write baos header)
                               (.write baos meta)
                               (.write baos value)
                               (let [bytes (.toByteArray baos)]
                                 (if expected-revision
                                   ;; FENCED. konserve has already compared the
                                   ;; revision it read against the caller's; this
                                   ;; closes the window BETWEEN that read and this
                                   ;; write, which is the half no counter can do.
                                   ;; Together they are the compare-and-set.
                                   ;;
                                   ;; What we read is in the operation's
                                   ;; `:fence-cell`, put there by `-read-header`,
                                   ;; because `-sync` runs on a DIFFERENT blob
                                   ;; record than the read did — `update-blob`
                                   ;; creates its own. An empty cell means no read
                                   ;; happened, which for a fenced write is
                                   ;; create-if-absent.
                                   (when-not (put-object-conditional (:client store) key bytes
                                                                     (or @(:fence-cell env) ::absent))
                                     (throw (ex-info (str "Conditional write rejected: the stored value is not "
                                                          "the one this write was derived from.")
                                                     {:type :konserve/revision-mismatch
                                                      :key key
                                                      :expected expected-revision})))
                                   (put-object (:client store) key bytes)))
                               (.close baos))
                             (throw (ex-info "Updating a row is only possible if header, meta and value are set."
                                             {:data @data})))
                           (reset! data {})))))
  (-close [_ env]
    (if (:sync? env) nil (go-try- nil)))
  (-get-lock [_ env]
    (if (:sync? env) true (go-try- true)))                       ;; May not return nil, otherwise eternal retries
  (-read-header [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                    ;; first access is always to header, after it is cached
                 (when-not @fetched-object
                   (reset! fetched-object (get-object (:client store) key)))
                 ;; PReadMissSafe: GET returns nil for an absent key. Signal not-found;
                 ;; io-operation's read-first path converts it to the caller's :not-found.
                 (when (nil? @fetched-object)
                   (throw (store-key-not-found-ex key)))
                 ;; Remember it for a conditional write or delete. konserve puts
                 ;; the cell into the env of such an operation only, and it lives
                 ;; as long as that operation.
                 (some-> (:fence-cell env) (reset! @fetched-object))
                 (Arrays/copyOfRange ^bytes @fetched-object (int 0) (int header-size)))))
  (-read-meta [_ meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (Arrays/copyOfRange ^bytes @fetched-object (int header-size) (int (+ header-size meta-size))))))
  (-read-value [_ meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [obj ^bytes @fetched-object]
                   (Arrays/copyOfRange obj (int (+ header-size meta-size)) (int (alength obj)))))))
  (-read-binary [_ meta-size locked-cb env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [obj ^bytes @fetched-object]
                   (locked-cb {:input-stream
                               (ByteArrayInputStream.
                                (Arrays/copyOfRange obj (int (+ header-size meta-size)) (int (alength obj))))
                               :size (- (alength obj) (+ header-size meta-size))})))))

  (-write-header [_ header env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (swap! data assoc :header header))))
  (-write-meta [_ meta env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (swap! data assoc :meta meta))))
  (-write-value [_ value _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (swap! data assoc :value value))))
  (-write-binary [_ _meta-size blob env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (swap! data assoc :value blob)))))

(defrecord RedisStore [client]
  ;; Redis evaluates the comparison — see `cas-script` — so konserve adds no
  ;; mechanism of its own: no sidecar blob, no lock it would take. Declared rather
  ;; than inferred from the domain, since reach and mechanism are separate
  ;; questions.
  PSelfConditionalWrite

  PConditionalWrite
  ;; `:global`. EVAL is atomic against every client of this Redis, not merely
  ;; those sharing a filesystem or a heap.
  (-conditional-write-domain [_] :global)

  PBackingStore
  (-create-blob [this store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (RedisBlob. this store-key (atom {}) (atom nil)))))
  (-delete-blob [_ store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (delete client store-key))))
  (-blob-exists? [_ store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (exists? client store-key))))
  (-copy [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (copy client from to))))
  (-atomic-move [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (copy client from to)
                 (delete client from))))
  (-migratable [_ _key _store-key env]
    (if (:sync? env) nil (go-try- nil)))
  (-migrate [_ _migration-key _key-vec _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  (-handle-foreign-key [_ _migration-key _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  (-create-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                ;; not needed (setup externally)
                (go-try- nil)))
  (-store-exists? [_ env]
    ;; konserve 0.9.407 probes this on connect and runs `-create-store` only for
    ;; a missing store. Ours is a no-op either way; the marker written by
    ;; `konserve.store/create-store` is what "exists" means here.
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (exists? client store-marker-key))))
  (-sync-store [_ env]
    (if (:sync? env) nil (go-try- nil)))
  (-delete-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (log/info :konserve.redis/delete-store "Deleting the store by deleting all keys.")
                 (doseq [key (list-objects client)]
                   (delete client key)))))
  (-keys [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (remove #{store-marker-key} (list-objects client)))))

  PKeyPageBackingStore
  ;; SCAN, not KEYS: bounded work per round trip, and the server is not blocked
  ;; for the length of the whole keyspace. The store owns the whole database
  ;; (there is no key prefix), so no MATCH; the marker is excluded as in `-keys`.
  (-key-page-blobs [_ cursor env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (key-page client cursor (:limit env 1000)))))

  PBatchDeleteBackingStore
  ;; Native rather than konserve's derived path over `-multi-delete-blobs`: that
  ;; one MGETs every doomed blob in full to learn whether it existed, which a
  ;; batch deletion does not need (missing counts as deleted), and does so in
  ;; chunks of 100. This is one DEL per 1000 keys and transfers no values.
  (-batch-delete-blobs [_ store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (batch-delete client store-keys))))

  PConditionalDeleteBackingStore
  (-conditional-delete? [_] true)
  (-delete-blob-if-unchanged [_ store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [result (delete-object-conditional client store-key @(:fence-cell env))]
                   (when-not (= :deleted result)
                     (throw (ex-info (str "Conditional delete rejected: the stored value is not "
                                          "the one this delete was derived from.")
                                     (cond-> {:type :konserve/revision-mismatch
                                              :key store-key
                                              :expected (:expected-revision env)}
                                       (= :absent result) (assoc :actual absent)))))))))

  PMultiWriteBackingStore
  (-multi-write-blobs
    [_ store-key-values env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (try
                   ;; Execute all writes in a single Redis transaction
                   (let [commands (for [[store-key data] store-key-values
                                        :let [{:keys [header meta value]} data
                                              baos (ByteArrayOutputStream. output-stream-buffer-size)]]
                                    (do
                                      (.write baos header)
                                      (.write baos meta)
                                      (.write baos value)
                                      (let [bytes (.toByteArray baos)]
                                        (.close baos)
                                        [store-key bytes])))

                         ;; Execute the Redis MULTI/EXEC transaction
                         _ (wcar client
                                 (car/multi)
                                 (doseq [[store-key bytes] commands]
                                   (car/set store-key bytes))
                                 (car/exec))

                         ;; If we get here, all writes succeeded
                         ;; Create a result map with all keys mapping to true
                         results (into {} (map (fn [[store-key _]] [store-key true]) store-key-values))]

                     results)

                   ;; Handle any transaction errors
                   (catch Exception _
                     (log/warn :konserve.redis/transaction-failed "Redis transaction failed")
                     (throw (ex-info "Redis transaction failed"
                                     {:type :not-supported
                                      :reason "Transaction failed"})))))))

  (-multi-delete-blobs [_ store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   (let [;; Check which keys exist before deleting
                         values (mget-objects client store-keys)
                         existing-keys (into #{}
                                             (keep (fn [[k v]] (when v k))
                                                   (map vector store-keys values)))
                         ;; Delete all keys in one call
                         _ (when (seq existing-keys)
                             (mdelete client (vec existing-keys)))]
                     ;; Return map showing which keys existed
                     (reduce (fn [acc k]
                               (assoc acc k (contains? existing-keys k)))
                             {}
                             store-keys))))))

  PMultiReadBackingStore
  (-multi-read-blobs [this store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   (let [;; MGET returns values in same order as keys
                         values (mget-objects client store-keys)]
                     ;; Build sparse map - only include keys with non-nil values
                     (reduce (fn [acc [store-key value]]
                               (if value
                                 ;; Create RedisBlob with pre-populated fetched-object (eager loading)
                                 (let [blob (RedisBlob. this store-key (atom {}) (atom value))]
                                   (assoc acc store-key blob))
                                 acc))
                             {}
                             (map vector store-keys values))))))))

;; Redis reads are read-miss-safe: -create-blob only constructs a RedisBlob (no
;; side effect), and -read-header throws store-key-not-found-ex when GET returns
;; nil. So io-operation skips the -blob-exists? (EXISTS) probe — a read is one GET,
;; and update-in/assoc-in/bassoc drop their probe too.
(extend-type RedisStore
  PReadMissSafe)

(defn- connect-client [client {:keys [opts] :as params}]
  (let [complete-opts (merge {:sync? true} opts)
        backing (RedisStore. client)
        params (store/wrap-credentials params)
        config (merge {:opts               complete-opts
                       :config             {:sync-blob? true
                                            :in-place? true
                                            :no-backup? true
                                            :lock-blob? true}
                       :buffer-size        (* 1024 1024)}
                      (dissoc params :opts :config))
        ;; `:config` IS forwarded now. It used to be dissoc'd, so the literal
        ;; default always won and a caller could not configure compression or
        ;; encryption at all -- the blob header carried a 0 whatever they
        ;; asked for. Merged onto the defaults rather than replacing them, so
        ;; a partial `:config` keeps the rest.
        ;;
        ;; Normalised BEFORE our own serializer default is filled: emitting
        ;; `:default-serializer` would trip konserve's deprecation warning on
        ;; every connect whatever the caller passed, and filling first would
        ;; let it occupy the slot and silently drop a caller's older spelling.
        config (-> config
                   (assoc :config (merge {:sync-blob? true
                                          :in-place? true
                                          :no-backup? true
                                          :lock-blob? true}
                                         (:config params)))
                   normalize-store-config
                   (update-in [:config :encoding]
                              #(merge {:serializer :FressianSerializer} %)))]
    (connect-default-store backing config)))

(defn- open-store [redis-spec {:keys [opts] :as params} mode]
  (async+sync (get opts :sync? true) *default-sync-translation*
              (go-try-
               ;; Konserve's attached identity config strips wrapped URIs and
               ;; absolute URI strings with userinfo. Other URI forms with
               ;; userinfo must be wrapped before that config is attached.
               (when (and mode (uri-userinfo? (:uri redis-spec)))
                 (throw (ex-info "Wrap the Redis URI string with konserve.secret/secret."
                                 {:type ::unwrapped-uri})))
               (let [client (redis-client redis-spec)]
                 (try
                   (when mode
                     (let [marker-exists? (exists? client store-marker-key)]
                       (case mode
                         :connect (when-not marker-exists?
                                    (throw (ex-info "Redis store does not exist." {:type ::store-not-found})))
                         :create (do
                                   (when marker-exists?
                                     (throw (ex-info "Redis store already exists." {:type ::store-already-exists})))
                                   (put-object client store-marker-key
                                               (.getBytes (str {:created-at (java.time.Instant/now)})
                                                          "UTF-8"))))))
                   (<?- (connect-client client params))
                   (catch Exception e
                     (close-owned-client client)
                     (throw e)))))))

(defn connect-store [redis-spec & {:as params}]
  (open-store redis-spec params nil))

(defn release
  "Must be called after work on database has finished in order to close connection"
  [store env]
  (async+sync (:sync? env) *default-sync-translation*
              (go-try- (close-owned-client (-> store :backing :client)))))

(defn delete-store [redis-spec & {:keys [opts]}]
  (let [complete-opts (merge {:sync? true} opts)]
    (async+sync (:sync? complete-opts) *default-sync-translation*
                (go-try-
                 (let [client (redis-client redis-spec)]
                   (try
                     (<?- (-delete-store (RedisStore. client) complete-opts))
                     (finally (close-owned-client client))))))))

(comment

  (require '[konserve.core :as k])

  (def redis-spec {:uri "redis://localhost:6379/"})

  (def test-client (redis-client redis-spec))

  (delete-store redis-spec :opts {:sync? true})

  (def store (connect-store redis-spec :opts {:sync? true}))

  (time (k/assoc-in store ["foo"] {:foo "baz"} {:sync? true}))

  (k/get-in store ["foo"] nil {:sync? true})

  (k/exists? store "foo" {:sync? true})

  (time (k/assoc-in store [:bar] 42 {:sync? true}))

  (k/update-in store [:bar] inc {:sync? true})

  (k/get-in store [:bar] nil {:sync? true})

  (k/dissoc store :bar {:sync? true})

  (k/append store :error-log {:type :horrible} {:sync? true})

  (k/log store :error-log {:sync? true})

  (k/keys store {:sync? true})

  (k/bassoc store :binbar (byte-array (range 10)) {:sync? true})

  (k/bget store :binbar (fn [{:keys [input-stream]}]
                          (map byte (slurp input-stream)))
          {:sync? true})

  ;; Multi-key atomic operations example
  (k/multi-assoc store
                 {:user1 {:name "Alice" :role "admin"}
                  :user2 {:name "Bob" :role "user"}
                  :config {:version "1.0"}}
                 {:sync? true})

  ;; Get the values
  (k/get store :user1 nil {:sync? true})
  (k/get store :user2 nil {:sync? true})
  (k/get store :config nil {:sync? true})

  ;; Clean up
  (k/dissoc store :user1 {:sync? true})
  (k/dissoc store :user2 {:sync? true})
  (k/dissoc store :config {:sync? true})

  (release store {:sync? true}))

(comment

  (require '[konserve.core :as k])
  (require '[clojure.core.async :refer [<!!]])

  (<!! (delete-store redis-spec :opts {:sync? false}))

  (def store (<!! (connect-store redis-spec :opts {:sync? false})))

  (time (<!! (k/assoc-in store ["foo" :bar] {:foo "baz"} {:sync? false})))

  (<!! (k/get-in store ["foo"] nil {:sync? false}))

  (<!! (k/exists? store "foo" {:sync? false}))

  (time (<!! (k/assoc-in store [:bar] 42 {:sync? false})))

  (<!! (k/update-in store [:bar] inc {:sync? false}))
  (<!! (k/get-in store [:bar] nil {:sync? false}))
  (<!! (k/dissoc store :bar {:sync? false}))

  (<!! (k/append store :error-log {:type :horrible} {:sync? false}))
  (<!! (k/log store :error-log {:sync? false}))

  (<!! (k/keys store {:sync? false}))

  (<!! (k/bassoc store :binbar (byte-array (range 10)) {:sync? false}))
  (<!! (k/bget store :binbar (fn [{:keys [input-stream]}]
                               (map byte (slurp input-stream)))
               {:sync? false}))

  ;; Multi-key atomic operations example (async)
  (<!! (k/multi-assoc store
                      {:user1 {:name "Alice" :role "admin"}
                       :user2 {:name "Bob" :role "user"}
                       :config {:version "1.0"}}
                      {:sync? false}))

  ;; Get the values
  (<!! (k/get store :user1 nil {:sync? false}))
  (<!! (k/get store :user2 nil {:sync? false}))
  (<!! (k/get store :config nil {:sync? false}))

  ;; Clean up
  (<!! (k/dissoc store :user1 {:sync? false}))
  (<!! (k/dissoc store :user2 {:sync? false}))
  (<!! (k/dissoc store :config {:sync? false}))

  (<!! (release store {:sync? false})))

;; =============================================================================
;; Multimethod Registration for konserve.store dispatch
;; =============================================================================

(defmethod store/-secret-aware? :redis [_] true)

(defmethod store/-connect-store :redis
  [config opts]
  (open-store config {:config (:config config) :opts (merge {:sync? false} opts)} :connect))

(defmethod store/-create-store :redis
  [config opts]
  (open-store config {:config (:config config) :opts (merge {:sync? false} opts)} :create))

(defmethod store/-store-exists? :redis
  [config opts]
  (async+sync (:sync? opts) *default-sync-translation*
              (go-try-
               (let [client (redis-client config)]
                 (try
                   (exists? client store-marker-key)
                   (finally (close-owned-client client)))))))

(defmethod store/-delete-store :redis
  [config opts]
  (delete-store config :opts (merge {:sync? false} opts)))

(defmethod store/-release-store :redis
  [_config store opts]
  ;; Release respecting caller's sync mode
  (release store opts))
