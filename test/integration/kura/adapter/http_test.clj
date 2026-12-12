(ns kura.adapter.http-test
  "The central question over HTTP, asked of the story of `kura.slice-test` and answered with its
  hand-computed figures: through the Ring handler, and once through a real socket."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [kura.adapter.http :as http]
            [kura.core :as core]
            [kura.port :as port]
            [kura.slice-test :refer [date issued-10-nov issued-31-oct]]
            [kura.system :as system])
  (:import (java.net ConnectException URI)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)))

(defn- story
  "S1 of `kura.slice-test`: c1 on Basic from 1 October, moved to Pro from 15 October on 10 November."
  []
  (let [jan (date "2026-01-01")]
    (doto (system/ledger)
      (core/record! (date "2026-09-01")
                    [{:fact :price :plan :basic :yen 3100 :from jan :tax-treatment :exclusive}
                     {:fact :price :plan :pro :yen 6200 :from jan :tax-treatment :exclusive}
                     {:fact :tax-rate :percent 10 :from jan}])
      (core/record! (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])
      (core/record! (date "2026-11-10") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-15")}]))))

(defn- read-json [s] (json/parse-string s true))
;; the expected figures as they come back through JSON: keywords as strings
(defn- as-json [x] (read-json (json/generate-string x)))

(defn- answer [handler request] (update (handler request) :body read-json))
(defn- ask [handler customer query]
  (answer handler {:request-method :get :uri (str "/customers/" customer "/owed") :query-string query}))

(defn- figures [invoice] (-> (dissoc invoice :because) (update :lines (partial mapv #(dissoc % :because)))))

(deftest the-route-answers-with-the-hand-computed-figures
  (let [handler (http/handler (story))
        october "start=2026-10-01&end=2026-11-01&known-on="]
    (testing "as known on 10 November, Basic 14 days (1400) + Pro 17 days (3400) + tax 480 = 5280"
      (let [{:keys [status headers body]} (ask handler "c1" (str october "2026-11-10"))]
        (is (= 200 status))
        (is (= "application/json" (headers "Content-Type")))
        (is (= (as-json issued-10-nov) (figures (get-in body [:because :invoice]))))
        (is (= {:total 5280 :action "charge" :due 5280} (select-keys body [:total :action :due])))
        (testing "with the reasons: dates as ISO strings, keywords as strings, no ids"
          (is (= {:plan-change {:plan "pro" :from "2026-10-15" :recorded "2026-11-10"}
                  :price {:plan "pro" :yen 6200 :tax-treatment "exclusive" :from "2026-01-01" :recorded "2026-09-01"}}
                 (get-in body [:because :invoice :lines 1 :because])))
          (is (= {:percent 10 :from "2026-01-01" :recorded "2026-09-01"}
                 (get-in body [:because :invoice :because :tax-rate]))))))
    (testing "the earlier as-known date gives the earlier answer: a full month of Basic, 3410"
      (let [{:keys [status body]} (ask handler "c1" (str october "2026-10-31"))]
        (is (= 200 status))
        (is (= (as-json issued-31-oct) (figures (get-in body [:because :invoice]))))
        (is (= 3410 (:total body)))))))

(deftest a-request-it-cannot-read-is-refused-with-the-parameter-named
  (let [handler (http/handler (story))
        refused (fn [customer query] ((juxt :status (comp :error :body)) (ask handler customer query)))]
    (is (= [400 "start: missing required key"] (refused "c1" "end=2026-11-01&known-on=2026-11-10")))
    (is (= [400 "known-on: should be a date like 2026-10-01"]
           (refused "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-13-01")))
    (is (= [400 "end 2026-10-01 should be after start 2026-10-01"]
           (refused "c1" "start=2026-10-01&end=2026-10-01&known-on=2026-11-10")))
    (testing "a customer not on record, or not yet on record on the as-known date"
      (is (= [404 "no customer \"nobody\" is on record as known on 2026-11-10"]
             (refused "nobody" "start=2026-10-01&end=2026-11-01&known-on=2026-11-10")))
      (is (= [404 "no customer \"c1\" is on record as known on 2026-09-30"]
             (refused "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-09-30"))))
    (testing "an unknown path, and a write"
      (is (= [404 "no such path"] ((juxt :status (comp :error :body)) (answer handler {:request-method :get :uri "/customers"}))))
      (is (= [405 "only GET is answered"]
             ((juxt :status (comp :error :body)) (answer handler {:request-method :post :uri "/customers/c1/owed"})))))))

(deftest a-failure-after-start-is-answered-500-without-its-cause
  (let [gone (reify port/Ledger (knowledge [_ _ _ _] (throw (IllegalStateException. "storage at localhost:4334 is gone"))))
        printed (java.io.StringWriter.)
        {:keys [status body]} (binding [*err* printed]
                                (ask (http/handler gone) "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-11-10"))]
    (is (= 500 status))
    (is (= {:error "the service failed to answer; the cause is in its error output"} body))
    (is (str/includes? (str printed) "IllegalStateException: storage at localhost:4334 is gone") "the cause, on stderr")
    (is (str/includes? (str printed) "\tat ") "with its stack trace")))

(deftest a-ratio-is-never-written-as-a-decimal
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A ratio reached the JSON writer: 1/3"
                        (#'http/to-json {:because {:amount 1/3}}))))

(deftest the-server-answers-on-a-socket-and-frees-it-when-halted
  (let [system (ig/init {::http/server {:ledger (story) :port 0}})
        port (::http/port (::http/server system))
        client (HttpClient/newHttpClient)
        get! #(.send client (.build (HttpRequest/newBuilder
                                     (URI. (str "http://localhost:" port "/customers/c1/owed"
                                                "?start=2026-10-01&end=2026-11-01&known-on=2026-10-31"))))
                     (HttpResponse$BodyHandlers/ofString))]
    (try
      (let [response (get!)]
        (is (= 200 (.statusCode response)))
        (is (= 3410 (:total (read-json (.body response))))))
      (finally (ig/halt! system)))
    (is (thrown? ConnectException (get!)))))
