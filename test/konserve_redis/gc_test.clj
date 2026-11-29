(ns konserve-redis.gc-test
  "Paged key listing and native batch deletion, unit-level and through
   `konserve.gc/sweep!`. Each test owns the whole Redis database (this backend
   has no key prefix), so each starts from an empty one."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.core.async :refer [<!!]]
            [konserve.core :as k]
            [konserve.gc :as gc]
            [konserve.impl.storage-layout :as sl]
            [konserve-redis.core :as redis]
            [taoensso.carmine :as car])
  (:import [java.util Date]))

(def redis-spec {:uri "redis://localhost:6379/" :pool {} :ssl-fn :none})

(defn- fresh-store [sync?]
  (redis/delete-store redis-spec)
  (let [st (redis/connect-store redis-spec :opts {:sync? sync?})]
    (if sync? st (<!! st))))

(defn- raw-put! [client ks]
  (car/wcar client (doseq [key ks] (car/set key "x"))))

(defn- all-pages
  "Every page from a nil cursor to a nil cursor, bounded so a cursor that never
   ends fails the test instead of hanging it."
  [backing limit sync?]
  (loop [cursor nil pages [] n 0]
    (when (> n 10000) (throw (ex-info "pagination did not terminate" {:pages (count pages)})))
    (let [env {:sync? sync? :limit limit}
          page (if sync?
                 (sl/-key-page-blobs backing cursor env)
                 (<!! (sl/-key-page-blobs backing cursor env)))
          _ (when (instance? Throwable page) (throw page))
          pages (conj pages page)]
      (if-let [c (:cursor page)]
        (do (is (not= cursor c) "a cursor must advance")
            (recur c pages (inc n)))
        pages))))

(deftest key-page-blobs-test
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (testing "an empty store ends with an empty page"
        (let [st (fresh-store sync?)
              pages (all-pages (:backing st) 10 sync?)]
          (is (= [] (mapcat :keys pages)))
          (is (nil? (:cursor (last pages))))))
      (testing "several pages: at most :limit keys each, together exactly the keys -keys lists"
        (let [st (fresh-store sync?)
              client (-> st :backing :client)
              ks (map #(str "k" %) (range 250))
              _ (raw-put! client (conj ks redis/store-marker-key))
              listed (set (sl/-keys (:backing st) {:sync? true}))
              pages (all-pages (:backing st) 7 sync?)
              paged (mapcat :keys pages)]
          (is (= (set ks) listed))
          (is (every? #(<= (count (:keys %)) 7) pages) "the limit holds on every page")
          (is (>= (count pages) (Math/ceil (/ 250 7))) "250 keys need at least 36 pages of 7")
          (is (= listed (set paged)) "no key skipped, the marker excluded")
          (is (nil? (:cursor (last pages))) "the scan ends")))
      (testing "the default limit is 1000"
        (let [st (fresh-store sync?)
              _ (raw-put! (-> st :backing :client) (map #(str "d" %) (range 1500)))
              env {:sync? sync?}
              page (if sync?
                     (sl/-key-page-blobs (:backing st) nil env)
                     (<!! (sl/-key-page-blobs (:backing st) nil env)))]
          (is (<= (count (:keys page)) 1000))
          (is (some? (:cursor page))))))))

(deftest key-page-carries-scan-surplus-test
  (testing "SCAN returning more keys than COUNT: the surplus is carried, not dropped,
            and no page exceeds the limit. Driven by a scripted SCAN, since a real
            one only over-returns under conditions a test cannot force."
    (let [script {"0" ["5" (mapv #(str "a" %) (range 10))]
                  "5" ["9" ["b0" "a9" redis/store-marker-key]]
                  "9" ["0" (mapv #(str "c" %) (range 4))]}
          counts (atom [])]
      (with-redefs [redis/scan-step (fn [_ cursor n] (swap! counts conj n) (script cursor))]
        (let [pages (loop [cursor nil pages []]
                      (let [page (redis/key-page nil cursor 3)
                            pages (conj pages page)]
                        (if-let [c (:cursor page)] (recur c pages) pages)))
              ks (mapcat :keys pages)]
          (is (every? #(<= (count (:keys %)) 3) pages))
          (is (= (set (concat (map #(str "a" %) (range 10)) ["b0"] (map #(str "c" %) (range 4))))
                 (set ks)))
          (is (= (count ks) (count (set ks))) "a duplicate within the carry is dropped")
          (is (every? pos? @counts) "COUNT is always positive")
          (is (= 3 (count @counts)) "SCAN is not called while the carry fills a page"))))))

(deftest batch-delete-blobs-test
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (let [st (fresh-store sync?)
            backing (:backing st)
            client (:client backing)
            present (mapv #(str "p" %) (range 2500))
            missing ["m1" "m2"]
            _ (raw-put! client (conj present "keep"))
            env {:sync? sync?}
            run #(if sync? (sl/-batch-delete-blobs backing % env) (<!! (sl/-batch-delete-blobs backing % env)))
            dels (atom [])
            real-del car/del
            result (with-redefs [car/del (fn [& args] (swap! dels conj (count args)) (apply real-del args))]
                     (run (into present missing)))]
        (is (= [1000 1000 502] @dels) "2502 keys are DEL commands of 1000, 1000 and 502")
        (is (= (set (into present missing)) (:deleted result)) "present and missing keys are deleted")
        (is (= {} (:failed result)))
        (is (= #{"keep"} (set (sl/-keys backing {:sync? true}))) "nothing else was touched")))
    (testing "a failing DEL puts exactly its chunk in :failed, other chunks still run"
      (let [st (fresh-store true)
            client (-> st :backing :client)
            ks (mapv #(str "f" %) (range 5))
            _ (raw-put! client ks)
            real-del car/del]
        (with-redefs [car/del (fn [& args]
                                (if (some #{"f2"} args)
                                  (throw (ex-info "provoked" {}))
                                  (apply real-del args)))]
          (let [{:keys [deleted failed]} (redis/batch-delete client ks 2)]
            (is (= #{"f0" "f1" "f4"} deleted))
            (is (= #{"f2" "f3"} (set (keys failed))))
            (is (every? #(instance? Exception %) (vals failed)))))
        (is (= #{"f2" "f3"} (set (sl/-keys (:backing st) {:sync? true}))))))
    (testing "an unreachable server: every key failed, none reported deleted"
      (let [backing (redis/->RedisStore (redis/redis-client {:uri "redis://localhost:1/" :pool :none :ssl-fn :none})
                                        (atom {}))
            r (sl/-batch-delete-blobs backing ["x" "y"] {:sync? true})]
        (is (= #{} (:deleted r)))
        (is (= #{"x" "y"} (set (keys (:failed r)))))))))

(deftest store-level-capabilities-test
  (let [st (fresh-store true)]
    (is (k/paged-keys? st))
    (is (k/batch-delete-capable? st))
    (k/assoc st :a 1 {:sync? true})
    (k/assoc st :b 2 {:sync? true})
    (testing "logical key pages"
      (let [page (k/key-page st nil {:sync? true :limit 10})]
        (is (= #{:a :b} (set (map :key (:keys page)))))))
    (testing "batch-dissoc with a missing key"
      (is (= #{:a :zzz} (set (k/batch-dissoc st [:a :zzz] {:sync? true}))))
      (is (= #{:b} (set (map :key (k/keys st {:sync? true}))))))))

(defn- sweep-scenario [sync?]
  (let [st (fresh-store sync?)
        <? (fn [x] (if sync? x (let [v (<!! x)] (when (instance? Throwable v) (throw v)) v)))
        all-keys (mapv #(keyword (str "n" %)) (range 40))
        live (set (take-nth 3 all-keys))
        _ (doseq [key all-keys] (<? (k/assoc st key {:v key} {:sync? sync?})))
        cutoff (Date. (+ (System/currentTimeMillis) 60000))
        pages (atom 0)
        batches (atom [])
        real-page redis/key-page
        real-delete redis/batch-delete]
    (with-redefs [k/keys (fn [& _] (throw (ex-info "full listing used" {})))
                  redis/key-page (fn [& args] (swap! pages inc) (apply real-page args))
                  redis/batch-delete (fn [client ks & more]
                                       (swap! batches conj (count ks))
                                       (apply real-delete client ks more))]
      (let [deleted (<? (gc/sweep! st live cutoff 4 {:sync? sync? :page-size 5}))]
        (is (= (set (remove live all-keys)) (set deleted)) "exactly the unreachable keys")
        (is (>= @pages 8) "40 keys in pages of 5: the sweep paged")
        (is (seq @batches) "deletion went through the native batch")
        (is (every? #(<= % 4) @batches) "in batches of at most :batch-size")))
    (is (= live (set (map :key (<? (k/keys st {:sync? sync?}))))) "the reachable keys survive")))

(deftest sweep-uses-pages-and-batch-delete-test
  (testing "sync" (sweep-scenario true))
  (testing "async" (sweep-scenario false)))
