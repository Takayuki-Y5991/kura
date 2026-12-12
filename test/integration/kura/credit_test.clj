(ns kura.credit-test
  "An overpayment settled under :carry-credit is a credit, read off issued facts and
  applied after tax to the next charges. Nothing stores a balance."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.system :as system]
            [kura.core :as core]
            [kura.slice-test :refer [date]]))

(def ^:private periods
  {:jul ["2026-07-01" "2026-08-01"] :aug ["2026-08-01" "2026-09-01"] :sep ["2026-09-01" "2026-10-01"]})

(defn- adjustment
  "The customer's adjustment for a period as known on the given date, with its reasons."
  [ledger known-on customer period]
  (core/owed-as-known ledger customer (zipmap [:start :end] (map date (periods period))) (date known-on)))

(defn- figures [adj] (dissoc adj :because))
(defn- credit [adj] (select-keys adj [:credit-balance :credit-applied :due]))
(defn- without-ids [entries] (set (map #(dissoc % :id) entries)))

(defn- issued [ledger known-on customer period]
  (get-in (adjustment ledger known-on customer period) [:because :issued]))
(defn- credits [ledger known-on customer]
  (get-in (adjustment ledger known-on customer :jul) [:because :credits]))

(defn- issue!
  "Issues the period's adjustment as computed on the given date, after checking it has the
  given amounts, settlement and credit applied."
  [ledger on customer period amounts]
  (let [adj (adjustment ledger on customer period)]
    (is (= amounts (-> (select-keys adj [:subtotal :tax :total :credit-applied])
                       (assoc :settled-as (:action adj)))))
    (core/issue! ledger (date on) customer (zipmap [:start :end] (map date (periods period))))))

(defn- ledger-with-rules
  "July has 31 days: Basic 100 a day, Pro 200, Max 300. Max carries credit, Pro refunds."
  []
  (doto (system/ledger)
    (core/record! (date "2026-06-01")
                  (into [{:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                         {:fact :policy :plan :max :on-overpayment :carry-credit :from (date "2026-01-01")}
                         {:fact :policy :plan :pro :on-overpayment :refund :from (date "2026-01-01")}]
                        (for [[plan yen] {:basic 3100 :pro 6200 :max 9300}]
                          {:fact :price :plan plan :yen yen :from (date "2026-01-01") :tax-treatment :exclusive})))))

(defn- downgrade-in-july!
  "Signs the customer up on plan on 1 July, issues July, and on 10 July records a move to
  Basic from 6 July."
  [ledger customer plan monthly]
  (core/record! ledger (date "2026-07-01")
                [{:fact :sign-up :customer customer :plan plan :from (date "2026-07-01")}])
  (issue! ledger "2026-07-02" customer :jul {:subtotal monthly :tax (/ monthly 10) :total (* 11 (/ monthly 10))
                                           :settled-as :charge :credit-applied 0})
  (core/record! ledger (date "2026-07-10")
                [{:fact :plan-change :customer customer :plan :basic :from (date "2026-07-06")}]))

(deftest a-refund-makes-no-credit
  (let [ledger (ledger-with-rules)]
    (downgrade-in-july! ledger "r" :pro 6200)
    (testing "July is now Pro 5 days (1000) + Basic 26 days (2600) = 3600 + 360 tax = 3960;
              6820 was issued, so 2860 is overpaid, and Pro refunds"
      (is (= {:subtotal -2600 :tax -260 :total -2860 :action :refund
              :credit-balance 0 :credit-applied 0 :due 0}
             (figures (adjustment ledger "2026-07-10" "r" :jul)))))
    (issue! ledger "2026-07-11" "r" :jul {:subtotal -2600 :tax -260 :total -2860
                                        :settled-as :refund :credit-applied 0})
    (testing "the refund is issued, and no credit entry comes of it"
      (is (empty? (credits ledger "2026-07-11" "r"))))
    (testing "so August is due in full: 3100 + 310"
      (is (= {:credit-balance 0 :credit-applied 0 :due 3410}
             (credit (adjustment ledger "2026-07-11" "r" :aug)))))))

(deftest a-carried-credit-reduces-later-charges
  (let [ledger (doto (ledger-with-rules) (downgrade-in-july! "c" :max 9300))
        jul-credit {:subtotal -5200 :tax -520 :total -5720 :action :carry-credit
                    :credit-balance 0 :credit-applied 0 :due 0}
        aug-as-known-11-jul {:credit-balance 5720 :credit-applied 3410 :due 0}
        sep-as-known-1-aug {:credit-balance 2310 :credit-applied 2310 :due 1100}]

    (testing "1: July is now Max 5 days (1500) + Basic 26 days (2600) = 4100 + 410 tax = 4510;
              10230 was issued, so 5720 is overpaid, and Max carries it"
      (is (= jul-credit (figures (adjustment ledger "2026-07-10" "c" :jul)))))
    (issue! ledger "2026-07-11" "c" :jul {:subtotal -5200 :tax -520 :total -5720
                                        :settled-as :carry-credit :credit-applied 0})
    (testing "1: issuing it under :carry-credit records a credit of 5720 for July"
      (is (= #{{:period-start (date "2026-07-01") :kind :made :amount 5720 :recorded (date "2026-07-11")}}
             (without-ids (credits ledger "2026-07-11" "c")))))

    (testing "2: August, Basic 3100 + 310 = 3410, is covered by the 5720 credit: 3410 applied, due 0;
              the invoice figures are untouched"
      (let [aug (adjustment ledger "2026-07-11" "c" :aug)]
        (is (= aug-as-known-11-jul (credit aug)))
        (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge} (select-keys aug [:subtotal :tax :total :action])))))
    (issue! ledger "2026-08-01" "c" :aug {:subtotal 3100 :tax 310 :total 3410
                                        :settled-as :charge :credit-applied 3410})

    (testing "2: 5720 - 3410 = 2310 is left and reduces September: 3410 - 2310 = 1100 due"
      (is (= sep-as-known-1-aug (credit (adjustment ledger "2026-08-01" "c" :sep)))))

    (testing "4: September names each credit entry behind the balance, with its period and recording"
      (let [entries (get-in (adjustment ledger "2026-08-01" "c" :sep) [:because :credits])
            id-of (fn [period total] (->> (issued ledger "2026-08-01" "c" period) (filter #(= total (:total %))) first :id))]
        (is (= #{{:period-start (date "2026-07-01") :kind :made :amount 5720 :recorded (date "2026-07-11")}
                 {:period-start (date "2026-08-01") :kind :used :amount 3410 :recorded (date "2026-08-01")}}
               (without-ids entries)))
        (testing "and each entry is the issued fact that made or used it"
          (is (= #{[:made (id-of :jul -5720)] [:used (id-of :aug 3410)]}
                 (set (map (juxt :kind :id) entries)))))))
    (issue! ledger "2026-09-01" "c" :sep {:subtotal 3100 :tax 310 :total 3410
                                        :settled-as :charge :credit-applied 2310})
    (testing "the credit is spent: 5720 - 3410 - 2310 = 0"
      (is (= {:credit-balance 0 :credit-applied 0 :due 0} (credit (adjustment ledger "2026-09-01" "c" :sep)))))

    (let [jul-before (issued ledger "2026-09-01" "c" :jul)]
      (core/record! ledger (date "2026-09-05")
                    [{:fact :plan-change-moved :customer "c" :from (date "2026-07-06") :to (date "2026-07-16")}])
      (testing "5: the downgrade really began on 16 July, after the credit was spent. July is now
                Max 15 days (4500) + Basic 16 days (1600) = 6100 + 610 = 6710; issued 10230 - 5720 = 4510,
                so 2200 is charged, with no credit left to apply"
        (is (= {:subtotal 2000 :tax 200 :total 2200 :action :charge
                :credit-balance 0 :credit-applied 0 :due 2200}
               (figures (adjustment ledger "2026-09-05" "c" :jul)))))
      (issue! ledger "2026-09-06" "c" :jul {:subtotal 2000 :tax 200 :total 2200
                                          :settled-as :charge :credit-applied 0})
      (testing "5: the correction is a new issued fact; the earlier ones read back unchanged"
        (let [jul-after (issued ledger "2026-09-06" "c" :jul)]
          (is (= (set jul-before) (set (remove #(= (date "2026-09-06") (:recorded %)) jul-after))))
          (is (= #{{:subtotal 9300 :tax 930 :total 10230 :settled-as :charge :credit-applied 0 :recorded (date "2026-07-02")}
                   {:subtotal -5200 :tax -520 :total -5720 :settled-as :carry-credit :credit-applied 0 :recorded (date "2026-07-11")}
                   {:subtotal 2000 :tax 200 :total 2200 :settled-as :charge :credit-applied 0 :recorded (date "2026-09-06")}}
                 (without-ids (map #(dissoc % :lines :because) jul-after))))
          (testing "and reconcile with July as now known: 10230 - 5720 + 2200 = 6710, 9300 - 5200 + 2000 = 6100,
                    930 - 520 + 200 = 610"
            (is (= {:subtotal 6100 :tax 610 :total 6710}
                   (select-keys (get-in (adjustment ledger "2026-09-06" "c" :jul) [:because :invoice]) [:subtotal :tax :total])
                   (into {} (for [k [:subtotal :tax :total]] [k (reduce + (map k jul-after))])))))
          (is (= {:subtotal 0 :tax 0 :total 0 :action :none :credit-balance 0 :credit-applied 0 :due 0}
                 (figures (adjustment ledger "2026-09-06" "c" :jul)))))))

    (testing "3: as known on earlier dates, after later credits, uses and corrections, everything reproduces"
      (is (= jul-credit (figures (adjustment ledger "2026-07-10" "c" :jul))))
      (is (= aug-as-known-11-jul (credit (adjustment ledger "2026-07-11" "c" :aug))))
      (is (= sep-as-known-1-aug (credit (adjustment ledger "2026-08-01" "c" :sep))))
      (is (= {:credit-balance 0 :credit-applied 0 :due 2200} (credit (adjustment ledger "2026-09-05" "c" :jul))))
      (is (= #{{:period-start (date "2026-07-01") :kind :made :amount 5720 :recorded (date "2026-07-11")}}
             (without-ids (credits ledger "2026-07-31" "c")))))))

(deftest credit-entries-recorded-on-one-day-come-in-the-order-recorded
  (let [ledger (doto (ledger-with-rules) (downgrade-in-july! "d" :max 9300))]
    (issue! ledger "2026-07-11" "d" :jul {:subtotal -5200 :tax -520 :total -5720
                                        :settled-as :carry-credit :credit-applied 0})
    ;; on the same day, September before August, so the order recorded is not the periods' order
    (issue! ledger "2026-07-11" "d" :sep {:subtotal 3100 :tax 310 :total 3410
                                        :settled-as :charge :credit-applied 3410})
    (issue! ledger "2026-07-11" "d" :aug {:subtotal 3100 :tax 310 :total 3410
                                        :settled-as :charge :credit-applied 2310})
    (testing "5720 made for July, 3410 used by September, then the 2310 left used by August, all on 11 July"
      (is (= [[:made 5720 (date "2026-07-01")] [:used 3410 (date "2026-09-01")] [:used 2310 (date "2026-08-01")]]
             (map (juxt :kind :amount :period-start) (credits ledger "2026-07-11" "d")))))))
