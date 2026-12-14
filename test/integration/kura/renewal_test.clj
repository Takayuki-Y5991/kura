(ns kura.renewal-test
  "Renewal issues each customer's month once it begins, for a tenant whose renewal rule says on:
  once, in order after the service was down, nothing after a cancellation, and the same ledger
  however often the run is stopped and run again."
  (:require [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [kura.adapter.schedule :as schedule]
            [kura.adapter.simulated-payments :as payments]
            [kura.core :as core]
            [kura.core.renewal :as renewal]
            [kura.port :as port]
            [kura.slice-test :refer [date]]
            [kura.system :as system])
  (:import (java.time Clock LocalDate ZoneOffset)))

(def a "cus_01JF3QA5K9D7G2H4B6C8E0R1A1")
(def b "cus_01JF3QA5K9D7G2H4B6C8E0R1B1")

(defn- story!
  "Basic at 3,100 a month; b signed up on 15 January and cancelled from 15 April, a on 31 January.
  Renewal on from 1 January unless renewal-from says otherwise (nil for no renewal rule)."
  ([ledger] (story! ledger "2026-01-01"))
  ([ledger renewal-from]
   (doto ledger
     (core/record! (date "2026-01-01")
                   (cond-> [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                            {:fact :tax-rate :percent 10 :from (date "2026-01-01")}]
                     renewal-from (conj {:fact :renewal :on true :from (date renewal-from)})))
     (core/record! (date "2026-01-15") [{:fact :sign-up :customer b :plan :basic :from (date "2026-01-15")}
                                        {:fact :cancellation :customer b :from (date "2026-04-15") :reason :customer-request}])
     (core/record! (date "2026-01-31") [{:fact :sign-up :customer a :plan :basic :from (date "2026-01-31")}]))))

(defn- days
  "Every day from 31 January to 31 May 2026 but 1 March to 10 April, when the service was down."
  []
  (remove #(and (.isAfter ^LocalDate % (date "2026-02-28")) (.isBefore ^LocalDate % (date "2026-04-11")))
          (take 121 (iterate #(.plusDays ^LocalDate % 1) (date "2026-01-31")))))

(defn- sparse-days
  "The days a stop-anywhere test runs on: the service up only on these, so each stop is replayed
  over few runs; 11 April catches up on 15 and 31 March."
  []
  (map date ["2026-01-31" "2026-02-15" "2026-02-28" "2026-04-11" "2026-04-30"]))

(defn- issued
  "What the customers were issued, as [customer start recorded recorded-by total], in order."
  [ledger]
  (vec (for [c [a b]
             {:keys [fact start recorded recorded-by total]} (core/history ledger c)
             :when (= :issued fact)]
         [c (str start) (str recorded) recorded-by total])))

(deftest each-month-is-issued-once-when-it-begins
  (let [ledger (story! (system/ledger))]
    (doseq [day (days)] (renewal/renew! ledger day))
    (is (= [[a "2026-01-31" "2026-01-31" "renewal" 3410]
            [a "2026-02-28" "2026-02-28" "renewal" 3410]
            ;; the month that began while the service was down, issued the day it was up again
            [a "2026-03-31" "2026-04-11" "renewal" 3410]
            [a "2026-04-30" "2026-04-30" "renewal" 3410]
            [a "2026-05-31" "2026-05-31" "renewal" 3410]
            ;; b's first month had begun when renewal first ran
            [b "2026-01-15" "2026-01-31" "renewal" 3410]
            [b "2026-02-15" "2026-02-15" "renewal" 3410]
            [b "2026-03-15" "2026-04-11" "renewal" 3410]]
           (issued ledger))
        "a by its anchor day 31, b's months none after its cancellation from 15 April")
    (testing "a day run twice issues nothing more"
      (is (= {a {:end :done :trail [[:find-next :not-due] [:collect-next :none]]}
              b {:end :done :trail [[:find-next :due] [:issue :nothing-to-settle] [:collect-next :none]]}}
             (update-vals (renewal/renew! ledger (date "2026-05-31")) #(dissoc % :ctx)))))))

(deftest stopped-before-any-step-and-run-again-the-ledger-is-the-same
  (let [whole (issued (doto (story! (system/ledger)) (#(doseq [day (sparse-days)] (renewal/renew! % day)))))
        steps (let [budget (atom Long/MAX_VALUE) ledger (story! (system/ledger))]
                (doseq [day (sparse-days)] (renewal/renew! ledger day {:budget budget}))
                (- Long/MAX_VALUE @budget))]
    (is (= 7 (count whole)) "a's five months to 30 April, b's three")
    (is (< 20 steps))
    (doseq [k (range steps)
            :let [ledger (story! (system/ledger))
                  budget (atom k)
                  ;; the day it stopped on: its run left steps undone
                  stopped-on (some (fn [day] (renewal/renew! ledger day {:budget budget}) (when-not (pos? @budget) day)) (sparse-days))]]
      (doseq [day (drop-while #(.isBefore ^LocalDate % stopped-on) (sparse-days))] (renewal/renew! ledger day))
      (is (= whole (issued ledger)) (str "stopped before step " k " on " stopped-on)))))

(deftest only-months-whose-first-day-renewal-is-on-for
  (testing "no renewal rule: nothing"
    (let [ledger (story! (system/ledger) nil)]
      (renewal/renew! ledger (date "2026-05-31"))
      (is (= [] (issued ledger)))))
  (testing "on from 1 March: the earlier months are left to issue by hand"
    (let [ledger (story! (system/ledger) "2026-03-01")]
      (renewal/renew! ledger (date "2026-03-31"))
      (is (= [[a "2026-03-31" "2026-03-31" "renewal" 3410] [b "2026-03-15" "2026-03-31" "renewal" 3410]]
             (issued ledger)))))
  (testing "off from 1 April, on again from 1 May: April's months are not renewed"
    (let [ledger (story! (system/ledger))]
      (renewal/renew! ledger (date "2026-03-31"))
      (core/record! ledger (date "2026-03-31") [{:fact :renewal :on false :from (date "2026-04-01")}
                                                {:fact :renewal :on true :from (date "2026-05-01")}])
      (renewal/renew! ledger (date "2026-05-31"))
      (is (= ["2026-01-31" "2026-02-28" "2026-03-31" "2026-05-31"]
             (sort (map str (port/issued-periods ledger a (date "2026-05-31")))))))))

(deftest issuing-by-hand-goes-on-beside-renewal
  (let [ledger (story! (system/ledger))]
    (core/issue! (core/acting-as ledger "desk") (date "2026-01-31") a {:start (date "2026-01-31") :end (date "2026-02-28")})
    (renewal/renew! ledger (date "2026-02-28"))
    (is (= [[a "2026-01-31" "2026-01-31" "desk" 3410] [a "2026-02-28" "2026-02-28" "renewal" 3410]]
           (filter #(= a (first %)) (issued ledger))))))

(defn- failing-for
  "The tenants, whose ledgers refuse to list what was issued to the customer."
  [tenants customer]
  (letfn [(wrap [ledger]
            (reify port/Ledger
              (knowledge [_ c s k] (port/knowledge ledger c s k))
              (record-issued! [_ on c s x d] (port/record-issued! ledger on c s x d))
              (issued-periods [_ c k] (if (= customer c) (throw (ex-info "the storage refused" {})) (port/issued-periods ledger c k)))
              (customers [_ k] (port/customers ledger k))
              (collections [_ c] (port/collections ledger c))
              (record-attempt! [_ on i x] (port/record-attempt! ledger on i x))
              (alone [_ f] (port/alone ledger f))
              (acting-as [_ who] (wrap (port/acting-as ledger who)))))]
    (reify port/Tenants
      (tenant-names [_] (port/tenant-names tenants))
      (open [_ t] (wrap (port/open tenants t))))))

(deftest the-schedule-renews-every-tenant-with-the-rule-on
  (let [tenants (system/tenants)
        _ (story! (core/create-tenant! tenants "oak"))
        _ (story! (core/create-tenant! tenants "elm") nil)
        gateway (payments/simulated)]
    (is (= {"oak" {:issued 3 :answered 3 :unanswered 0}} (schedule/tick! tenants (date "2026-02-15") gateway))
        "elm has no renewal rule")
    (is (= {} (schedule/tick! tenants (date "2026-02-15") gateway)) "nothing twice")
    (testing "a failure is told and stops no other customer"
      (is (= {"elm" {:issued 0 :answered 0 :unanswered 0 :errors {a "the storage refused"}}
              "oak" {:issued 1 :answered 1 :unanswered 0 :errors {a "the storage refused"}}}
             (schedule/tick! (failing-for tenants a) (date "2026-03-15") gateway))
          "b's March in oak; a's months wait for the next run"))
    (testing "the keys are random, so two tenants sharing a gateway never share one"
      (is (every? #(re-matches #"kura_[0-9a-f-]{36}" %) (map :key (payments/charges gateway)))))
    (testing "the service's key runs it at start on its clock, and logs a line per tenant"
      (let [lines (atom [])
            clock (Clock/fixed (.toInstant (.atStartOfDay (date "2026-04-15") ZoneOffset/UTC)) ZoneOffset/UTC)
            executor (ig/init-key ::schedule/renewal {:tenants tenants :payments gateway :log #(swap! lines conj %) :clock clock})]
        (try (loop [n 0] (when (and (empty? @lines) (< n 100)) (Thread/sleep 50) (recur (inc n))))
             (is (= ["renewal 2026-04-15 tenant=oak issued=2 collected=2 unanswered=0"] (filterv #(re-find #"oak issued" %) @lines)))
             (finally (ig/halt-key! ::schedule/renewal executor)))
        (is (.isShutdown executor))))))

;; --- collection

(defn- keys-from
  "A new key per call: k1, k2, ... as the schedule's random ones would be, but readable."
  []
  (let [n (atom 0)] #(str "k" (swap! n inc))))

(defn- collected
  "What the ledger holds of each charge's collection, as [customer start due [[amount outcome] ...]]."
  [ledger]
  (vec (for [c [a b] {:keys [start due attempts]} (port/collections ledger c)]
         [c (str start) due (mapv (juxt :amount :outcome) attempts)])))

(defn- run-days!
  "Renews on each day from the first, with the gateway and a key source; budget stops it."
  [ledger days gateway new-key budget]
  (doseq [day days] (renewal/renew! ledger day {:payments gateway :new-key new-key :budget budget})))

(deftest what-is-issued-is-collected-once
  (let [ledger (story! (system/ledger))
        gateway (payments/simulated)]
    (run-days! ledger (days) gateway (keys-from) nil)
    (is (= [[a "2026-01-31" 3410 [[3410 :paid]]] [a "2026-02-28" 3410 [[3410 :paid]]] [a "2026-03-31" 3410 [[3410 :paid]]]
            [a "2026-04-30" 3410 [[3410 :paid]]] [a "2026-05-31" 3410 [[3410 :paid]]]
            [b "2026-01-15" 3410 [[3410 :paid]]] [b "2026-02-15" 3410 [[3410 :paid]]] [b "2026-03-15" 3410 [[3410 :paid]]]]
           (collected ledger)))
    (is (= 8 (count (payments/charges gateway))) "one charge per amount due")
    (testing "the history tells the attempt, then its answer, recorded by renewal"
      (is (= [{:fact :collection :start (date "2026-01-31") :amount 3410 :key "k1" :recorded (date "2026-01-31") :recorded-by "renewal"}
              {:fact :collected :start (date "2026-01-31") :key "k1" :outcome :paid :reference "sim_1"
               :recorded (date "2026-01-31") :recorded-by "renewal"}]
             (take 2 (filter #(#{:collection :collected} (:fact %)) (core/history ledger a))))))))

(deftest stopped-anywhere-and-run-again-each-amount-is-charged-once
  (let [whole (let [ledger (story! (system/ledger))] (run-days! ledger (sparse-days) (payments/simulated) (keys-from) nil) (collected ledger))
        steps (let [budget (atom Long/MAX_VALUE)]
                (run-days! (story! (system/ledger)) (sparse-days) (payments/simulated) (keys-from) budget)
                (- Long/MAX_VALUE @budget))]
    (is (= 7 (count whole)))
    (is (< 40 steps))
    (doseq [k (range steps)
            :let [ledger (story! (system/ledger))
                  gateway (payments/simulated)
                  new-key (keys-from)
                  budget (atom k)
                  stopped-on (some (fn [day] (run-days! ledger [day] gateway new-key budget) (when-not (pos? @budget) day)) (sparse-days))]]
      (run-days! ledger (drop-while #(.isBefore ^LocalDate % stopped-on) (sparse-days)) gateway new-key nil)
      (is (= whole (collected ledger)) (str "stopped before step " k " on " stopped-on))
      (is (= 7 (count (payments/charges gateway))) (str "charges, stopped before step " k)))))

(deftest a-gateway-that-does-not-answer-is-asked-again-under-the-same-key
  (doseq [failure [:fail-before :fail-after]]
    (let [ledger (story! (system/ledger))
          ;; the first call of all fails; every later call is paid
          gateway (payments/simulated #(if (= 1 (:call %)) failure :paid))]
      (run-days! ledger [(date "2026-01-31")] gateway (keys-from) nil)
      (is (= [[a "2026-01-31" 3410 [[3410 nil]]] [b "2026-01-15" 3410 [[3410 :paid]]]] (collected ledger))
          (str failure ": a's attempt left unanswered, b's run goes on"))
      (run-days! ledger [(date "2026-02-01")] gateway (keys-from) nil)
      (is (= [[a "2026-01-31" 3410 [[3410 :paid]]] [b "2026-01-15" 3410 [[3410 :paid]]]] (collected ledger)))
      (is (= ["k1" "k2"] (sort (map :key (payments/charges gateway)))) (str failure ": a charged once, under its first key")))))

(deftest a-declined-attempt-stays-declined-and-nothing-is-collected-without-a-charge
  (let [ledger (story! (system/ledger))
        gateway (payments/simulated #(if (= b (:customer %)) :declined :paid))]
    (run-days! ledger [(date "2026-01-31") (date "2026-02-01")] gateway (keys-from) nil)
    (is (= [[a "2026-01-31" 3410 [[3410 :paid]]] [b "2026-01-15" 3410 [[3410 :declined]]]] (collected ledger)))
    (testing "a refund issued by hand, and what was issued before renewal was on, are not collected"
      (let [ledger (story! (system/ledger) "2026-02-01")
            gateway (payments/simulated)]
        (core/issue! ledger (date "2026-01-31") a {:start (date "2026-01-31") :end (date "2026-02-28")})
        ;; Basic's price corrected to half from the start: a's first month was overpaid
        (core/record! ledger (date "2026-02-10") [{:fact :policy :plan :basic :on-overpayment :refund :from (date "2026-01-01")}
                                                  {:fact :price :plan :basic :yen 1550 :from (date "2026-01-01") :tax-treatment :exclusive}])
        (is (= :refund (:action (core/issue! ledger (date "2026-02-10") a {:start (date "2026-01-31") :end (date "2026-02-28")}))))
        (run-days! ledger [(date "2026-02-10")] gateway (keys-from) nil)
        (is (= [[a "2026-01-31" 3410 []]] (filter #(= a (first %)) (collected ledger)))
            "the charge issued on 31 January, before renewal was on, is not collected; the refund is no charge")
        (is (not-any? #(= a (:customer %)) (payments/charges gateway)))))))

;; --- retries and cancellation after the last decline

(defn- retries! [ledger on days]
  (core/record! ledger (date on) [{:fact :retries :days days :from (date "2026-01-01")}]))

(defn- cancellations
  "The customer's cancellations for a failed payment (b also has its own, from 15 April)."
  [ledger customer]
  (vec (for [{:keys [fact from reason recorded recorded-by]} (core/history ledger customer)
             :when (and (= :cancellation fact) (= :payment-failed reason))]
         [(str from) reason (str recorded) recorded-by])))

(defn- attempts-of
  "The customer's attempts for its first amount: [[day answered outcome] ...]."
  [ledger customer]
  (mapv (juxt (comp str :answered) :outcome) (:attempts (first (port/collections ledger customer)))))

(defn- february [] (take 20 (iterate #(.plusDays ^LocalDate % 1) (date "2026-01-31"))))

(deftest a-declined-amount-is-retried-on-the-rules-days-then-the-customer-is-cancelled
  (let [ledger (doto (story! (system/ledger)) (retries! "2026-01-31" [1 3 7]))
        gateway (payments/simulated #(if (= b (:customer %)) :declined :paid))]
    (run-days! ledger (february) gateway (keys-from) nil)
    (is (= [["2026-01-31" :declined] ["2026-02-01" :declined] ["2026-02-03" :declined] ["2026-02-07" :declined]]
           (attempts-of ledger b))
        "first declined on 31 January, retried one, three and seven days after")
    (is (= [["2026-02-15" :payment-failed "2026-02-07" "renewal"]] (cancellations ledger b))
        "cancelled from the end of its last issued period, the day the last retry was declined")
    (is (= ["2026-01-15"] (map str (sort (port/issued-periods ledger b (date "2026-02-19"))))) "nothing issued after")
    (is (= [] (cancellations ledger a)) "a paid")
    (is (= 3410 (:due (first (port/collections ledger b)))) "the declined amount stays due on record")))

(deftest changing-the-retry-rule-changes-the-days-with-no-code-change
  (let [ledger (doto (story! (system/ledger)) (retries! "2026-01-31" [2]))
        gateway (payments/simulated #(if (= b (:customer %)) :declined :paid))]
    (run-days! ledger (february) gateway (keys-from) nil)
    (is (= [["2026-01-31" :declined] ["2026-02-02" :declined]] (attempts-of ledger b)))
    (is (= [["2026-02-15" :payment-failed "2026-02-02" "renewal"]] (cancellations ledger b))))
  (testing "no retry: cancelled at the first decline"
    (let [ledger (doto (story! (system/ledger)) (retries! "2026-01-31" []))]
      (run-days! ledger (february) (payments/simulated #(if (= b (:customer %)) :declined :paid)) (keys-from) nil)
      (is (= [["2026-01-31" :declined]] (attempts-of ledger b)))
      (is (= [["2026-02-15" :payment-failed "2026-01-31" "renewal"]] (cancellations ledger b))))))

(deftest a-retry-paid-ends-the-retries
  (let [ledger (doto (story! (system/ledger)) (retries! "2026-01-31" [1 3 7]))
        ;; b's first attempt of all is declined, every later one paid
        gateway (payments/simulated #(if (and (= b (:customer %)) (= "k2" (:key %))) :declined :paid))]
    (run-days! ledger (february) gateway (keys-from) nil)
    (is (= [["2026-01-31" :declined] ["2026-02-01" :paid]] (attempts-of ledger b)))
    (is (= [] (cancellations ledger b)))
    (is (= ["2026-01-15" "2026-02-15"] (map str (sort (port/issued-periods ledger b (date "2026-02-19"))))))))

(deftest a-withdrawn-cancellation-for-a-failed-payment-is-not-made-again
  (let [ledger (doto (story! (system/ledger)) (retries! "2026-01-31" []))
        gateway (payments/simulated #(if (= b (:customer %)) :declined :paid))]
    (run-days! ledger [(date "2026-01-31")] gateway (keys-from) nil)
    (core/record! ledger (date "2026-02-01") [{:fact :cancellation-withdrawn :customer b :from (date "2026-02-15")}])
    (run-days! ledger [(date "2026-02-01") (date "2026-02-02")] gateway (keys-from) nil)
    (is (= [["2026-02-15" :payment-failed "2026-01-31" "renewal"]] (cancellations ledger b)))
    (is (= [["2026-01-31" :declined]] (attempts-of ledger b)) "and the amount is not tried again")))

(deftest retries-stopped-anywhere-and-run-again-charge-and-cancel-once
  (let [days (map date ["2026-01-31" "2026-02-01" "2026-02-03"])
        fresh #(doto (story! (system/ledger)) (retries! "2026-01-31" [1 3]))
        script #(if (= b (:customer %)) :declined :paid)
        state (fn [ledger] [(collected ledger) (cancellations ledger b)])
        whole (let [ledger (fresh)] (run-days! ledger days (payments/simulated script) (keys-from) nil) (state ledger))
        steps (let [budget (atom Long/MAX_VALUE)]
                (run-days! (fresh) days (payments/simulated script) (keys-from) budget)
                (- Long/MAX_VALUE @budget))]
    (is (= [["2026-02-15" :payment-failed "2026-02-03" "renewal"]] (second whole)))
    (doseq [k (range steps)
            :let [ledger (fresh)
                  gateway (payments/simulated script)
                  new-key (keys-from)
                  budget (atom k)
                  stopped-on (some (fn [day] (run-days! ledger [day] gateway new-key budget) (when-not (pos? @budget) day)) days)]]
      (run-days! ledger (drop-while #(.isBefore ^LocalDate % stopped-on) days) gateway new-key nil)
      (is (= whole (state ledger)) (str "stopped before step " k " on " stopped-on))
      ;; one answer per attempt: a's first, b's first and two retries
      (is (= 4 (count (:answers @(:state gateway)))) (str "attempts asked, stopped before step " k))
      (is (= 1 (count (payments/charges gateway))) (str "charges, stopped before step " k)))))
