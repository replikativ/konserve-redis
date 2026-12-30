(ns konserve-redis.core-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.core.async :refer [<!!]]
            [clojure.string :as str]
            [konserve.compliance-test :refer [compliance-test
                                              conditional-write-compliance-test]]
            [konserve.core :as k]
            [konserve.impl.storage-layout :as sl]
            [konserve.secret :as secret]
            [konserve-redis.core :as redis]
            [konserve.store :as store]
            [taoensso.carmine :as car])
  (:import [java.net URI]
           [java.util UUID]))

;; Local Redis configuration (docker-compose up -d)
(def redis-spec {:uri "redis://localhost:6379/"
                 :pool {}   ;; Use default pool for tests
                 :ssl-fn :none  ;; Disable SSL for local testing
                 :id (UUID/randomUUID)  ;; Unique store identifier
                 })

(deftest redis-connection-test
  (testing "Basic Redis connection"
    (let [client (redis/redis-client redis-spec)]
      (is (= "PONG" (taoensso.carmine/wcar client (taoensso.carmine/ping)))))))

(deftest redis-store-connect-test
  (testing "Konserve Redis store connection"
    (let [store (redis/connect-store redis-spec :opts {:sync? true})]
      (is (not (nil? store)))
      (redis/release store {:sync? true}))))

(defn- failure [f]
  (try (f) nil (catch Exception e e)))

(defn- credential-free? [value credentials]
  (let [printed (pr-str value)]
    (not-any? #(str/includes? printed %) credentials)))

(deftest redis-secret-credentials-test
  (let [opts {:sync? true}
        admin (redis/redis-client (assoc redis-spec :uri "redis://localhost:6379/15" :pool :none))
        username (str "konserve-test-" (random-uuid))
        password (str "credential-" (random-uuid))
        uri (str "redis://" username ":" password "@localhost:6379/15")
        encryption-key (secret/secret (apply str (repeat 64 "b")))
        spec (assoc redis-spec :backend :redis :uri (secret/secret uri)
                    :config {:encoding {:encryptor {:type :aes-gcm :key encryption-key}}})
        credentials [username password]
        key (random-uuid)
        value {:value 42}]
    (car/wcar admin (car/redis-call ["ACL" "SETUSER" username "on" (str ">" password) "~*" "+@all"]))
    (try
      (testing "a missing store error keeps the connection credentials out of its diagnostics"
        (let [e (failure #(store/connect-store spec opts))]
          (is (= ::redis/store-not-found (:type (ex-data e))))
          (is (true? (credential-free? [(ex-message e) (ex-data e)] credentials)))))
      (let [st (store/create-store spec opts)]
        (try
          (is (identical? (:uri spec) (get-in st [:backing :client ::redis/credentials :uri])))
          (is (true? (credential-free? st credentials)))
          (is (redis/exists? admin redis/store-marker-key) "Carmine selects the URI's database after AUTH")
          (k/assoc st key value opts)
          (is (= encryption-key (get-in st [:config :encryptor :key])))
          (testing "releasing a borrower leaves the original pool open"
            (let [shared (assoc spec :pool (-> st :backing :client :pool))
                  borrower (store/connect-store shared opts)]
              (store/release-store shared borrower opts)
              (is (= value (k/get st key nil opts)))))
          (testing "wrapped and plain URI and password configs can read the same store"
            (let [user-uri (str "redis://" username "@localhost:6379/15")]
              (doseq [config [(assoc spec :uri (secret/ref (constantly uri)))
                              (assoc spec :uri uri)
                              (assoc spec :uri user-uri :password (secret/secret password))
                              (assoc spec :uri user-uri :password (secret/ref (constantly password)) :pool :none)
                              (assoc spec :uri user-uri :password password)]]
                (let [connected (store/connect-store config opts)]
                  (try
                    (k/assoc connected key value opts)
                    (is (= value (k/get connected key nil opts)))
                    (is (true? (credential-free? connected credentials)))
                    (finally (store/release-store config connected opts)))))))
          (testing "an existing store error contains neither the URI username nor the password"
            (let [e (failure #(store/create-store (assoc spec :uri uri) opts))]
              (is (= ::redis/store-already-exists (:type (ex-data e))))
              (is (true? (credential-free? [(ex-message e) (ex-data e)] credentials)))))
          (testing "a failed authentication cannot reuse the authenticated connection"
            (let [wrong-password (str password "-wrong")
                  config (assoc spec
                                :pool (-> st :backing :client :pool)
                                :uri (secret/ref (constantly (str/replace uri password wrong-password))))
                  e (failure #(store/connect-store config opts))]
              (is (= ::redis/connect-failed (-> e ex-cause ex-data :type)))
              (is (true? (credential-free? e (conj credentials wrong-password))))
              (is (= value (k/get st key nil opts)))))
          (testing "authentication errors may echo the credentials"
            (let [e (with-redefs [car/auth (fn [& _] (throw (ex-info uri {:uri uri})))]
                      (failure #(store/connect-store spec opts)))]
              (is (instance? Exception e))
              (is (true? (credential-free? e credentials)))))
          (finally
            (k/dissoc st key opts)
            (store/release-store spec st opts)
            (redis/delete admin redis/store-marker-key))))
      (finally
        (car/wcar admin (car/redis-call ["ACL" "DELUSER" username]))))))

(deftest redis-credential-errors-test
  (let [password "credential-in-malformed-uri"
        uri (str "redis://test-user:" password "@localhost:invalid port/")
        encryption-key (secret/secret (apply str (repeat 64 "b")))
        spec (assoc redis-spec :backend :redis :uri (secret/secret uri)
                    :config {:encoding {:encryptor {:type :aes-gcm :key encryption-key}}})]
    (doseq [config [spec (assoc spec :uri uri) (assoc spec :uri (secret/ref (constantly uri)))]]
      (let [e (<!! (store/connect-store config {:sync? false}))]
        (is (= ::redis/connection-configuration-failed (:type (ex-data e))))
        (is (true? (credential-free? [(ex-message e) (ex-data e) e] [password "test-user"])))))
    (testing "URI forms konserve cannot redact are refused before attaching store config"
      (let [relative-uri (str "//test-user:" password "@localhost:6379/")]
        (doseq [value [relative-uri (URI. (str "redis:" relative-uri))]]
          (let [e (failure #(store/connect-store (assoc spec :uri value) {:sync? true}))]
            (is (= ::redis/unwrapped-uri (:type (ex-data e))))
            (is (true? (credential-free? e [password "test-user"])))))))))

(deftest redis-compliance-sync-test
  (let [spec (assoc redis-spec :backend :redis)]
    ;; Clean up first
    (try (store/delete-store spec {:sync? true}) (catch Exception _))

    ;; Create and test
    (let [st (store/create-store spec {:sync? true})]
      (testing "Compliance test with synchronous store"
        (compliance-test st))
      (redis/release st {:sync? true})
      (store/delete-store spec {:sync? true}))))

(deftest redis-conditional-write-test
  (testing "the `:expected-revision` contract against a real Redis.

            konserve's shared contract, not a restatement of it here — a backend
            that restates it drifts. A store without the capability passes the
            same suite by refusing, so this is the same call either way."
    (let [spec (assoc redis-spec :backend :redis :id (UUID/randomUUID))]
      (try (store/delete-store spec {:sync? true}) (catch Exception _))
      (let [st (store/create-store spec {:sync? true})]
        (try
          (is (= :global (k/conditional-write-domain st))
              "EVAL is atomic against every client of this Redis, not just this host")
          (is (k/conditional-dissoc? st) "the contract must not pass by refusing deletes")
          (conditional-write-compliance-test st)
          (finally
            (redis/release st {:sync? true})
            (store/delete-store spec {:sync? true})))))))

(deftest redis-conditional-delete-race-test
  (testing "another writer replaces the key after konserve read it for a conditional
            delete and before Redis deletes: the newer value survives. konserve's own
            check has passed by then, so only the condition in the script can refuse."
    (let [spec (assoc redis-spec :backend :redis :id (UUID/randomUUID))
          _ (try (store/delete-store spec {:sync? true}) (catch Exception _))
          st (store/create-store spec {:sync? true})
          other (store/connect-store spec {:sync? true})
          delete-object-conditional redis/delete-object-conditional]
      (try
        (doseq [sync? [true false]
                [meanwhile actual] [[#(k/assoc other % {:v :newer} {:sync? true}) nil]
                                    [#(k/dissoc other % {:sync? true}) k/absent]]
                :let [key [:contested sync? actual]
                      delete! (fn [rev]
                                (try (let [r (k/dissoc st key {:sync? sync? :expected-revision rev})]
                                       (if sync? r (<!! r)))
                                     (catch Exception e e)))]]
          (k/assoc st key {:v :read} {:sync? true})
          (let [refusal (with-redefs [redis/delete-object-conditional
                                      (fn [& args]
                                        (meanwhile key)
                                        (apply delete-object-conditional args))]
                          (delete! (k/revision st key {:sync? true})))]
            (is (= :konserve/revision-mismatch (:type (ex-data refusal))))
            (is (= actual (:actual (ex-data refusal)))))
          (when-not actual
            (is (= {:v :newer} (k/get st key nil {:sync? true})))
            (is (true? (delete! (k/revision st key {:sync? true})))))
          (is (false? (k/exists? st key {:sync? true})))
          (k/assoc st key {:v :again} {:sync? true :expected-revision k/absent})
          (is (= {:v :again} (k/get st key nil {:sync? true})) "the delete left nothing behind"))
        (finally
          (doseq [s [st other]] (redis/release s {:sync? true}))
          (store/delete-store spec {:sync? true}))))))

(deftest redis-concurrent-fenced-counter-test
  (testing "concurrent increments converge when the caller fences and retries, and
            no update is lost. Five threads, ten increments each, five store
            instances against one Redis — the case an unfenced read-modify-write
            gets wrong, since konserve's blob lock here is a no-op."
    (let [spec (assoc redis-spec :backend :redis :id (UUID/randomUUID))]
      (try (store/delete-store spec {:sync? true}) (catch Exception _))
      (let [init (store/create-store spec {:sync? true})
            _ (k/assoc-in init [:counter] 0 {:sync? true})
            _ (redis/release init {:sync? true})
            threads 5 per-thread 10
            expected (* threads per-thread)
            conflicts (atom 0)
            unexpected (atom [])
            fs (doall
                (for [_ (range threads)]
                  (future
                    (let [st (store/connect-store spec {:sync? true})]
                      (try
                        (dotimes [_ per-thread]
                          (loop [tries 0]
                            (let [rev (k/revision st :counter {:sync? true})
                                  r (try (k/update-in st [:counter] (fnil inc 0)
                                                      {:sync? true :expected-revision rev})
                                         ::ok
                                         (catch Exception e (or (:type (ex-data e)) ::other)))]
                              (cond
                                (= ::ok r) :done
                                (= :konserve/revision-mismatch r)
                                (do (swap! conflicts inc)
                                    (when (< tries 500) (recur (inc tries))))
                                :else (swap! unexpected conj r)))))
                        (finally (redis/release st {:sync? true})))))))]
        (doseq [f fs] @f)
        (let [fin (store/connect-store spec {:sync? true})]
          (is (empty? @unexpected) (str "unexpected failures: " (pr-str @unexpected)))
          (is (= expected (k/get-in fin [:counter] nil {:sync? true}))
              "every increment must survive")
          (is (pos? @conflicts)
              (str "the threads must actually have contended (" @conflicts "); "
                   "a run with none shows the fence held but not that it was needed"))
          (redis/release fin {:sync? true}))
        (store/delete-store spec {:sync? true})))))

(deftest redis-compliance-async-test
  (let [spec (assoc redis-spec :backend :redis)]
    ;; Clean up first
    (try (<!! (store/delete-store spec {:sync? false})) (catch Exception _))

    ;; Create and test
    (let [st (<!! (store/create-store spec {:sync? false}))]
      (testing "Compliance test with asynchronous store"
        (compliance-test st))
      (<!! (redis/release st {:sync? false}))
      (<!! (store/delete-store spec {:sync? false})))))

(deftest redis-read-miss-safe-marker-test
  (testing "Redis backing implements PReadMissSafe (io-operation skips the EXISTS probe on reads)"
    (let [store (redis/connect-store redis-spec :opts {:sync? true})]
      (is (satisfies? sl/PReadMissSafe (:backing store)))
      (redis/release store {:sync? true}))))
