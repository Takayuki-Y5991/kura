(ns kura.demo-test
  "The demo's story keeps its figures, and the demo still prints, so it cannot rot."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kura.demo :as demo])
  (:import (java.time LocalDate)))

(defn- date [s] (LocalDate/parse s))
(defn- figures [inv] (-> (select-keys inv [:lines :subtotal :tax :total])
                         (update :lines (partial mapv #(dissoc % :because)))))
(defn- invoice [adj] (figures (get-in adj [:because :invoice])))
(defn- settled [adj] (select-keys adj [:subtotal :tax :total :action :credit-balance :credit-applied :due]))

(deftest the-demo-story-keeps-its-figures
  (let [s (demo/story)]
    (testing "July is 31 days: Basic 3100 + 10% tax 310 = 3410, issued on sign-up"
      (is (= {:lines [{:plan :basic :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410}
             (invoice (:july-first s))
             (figures (:july-before s)))))
    (testing "Pro backdated to 11 July: Basic 10 days 3100 x 10/31 = 1000, Pro 21 days 6200 x 21/31 = 4200;
              5200 + 520 = 5720"
      (is (= {:lines [{:plan :basic :days 10 :amount 1000} {:plan :pro :days 21 :amount 4200}]
              :subtotal 5200 :tax 520 :total 5720}
             (figures (:july-after s)))))
    (testing "adjustment: 5720 - 3410 = 2310 (2100 + 210), charged"
      (is (= {:subtotal 2100 :tax 210 :total 2310 :action :charge :credit-balance 0 :credit-applied 0 :due 2310}
             (settled (:july-adjustment s)))))
    (testing "August, Pro 31 days: 6200 + 620 = 6820"
      (is (= 6820 (:total (:august s)))))
    (testing "the September Pro price corrected from 5610 to 6510: 5610 + 561 = 6171 before, 6510 + 651 = 7161 after"
      (is (= [5610 6510] (map :yen [(:rise s) (:rise-corrected s)])))
      (is (= (date "2026-08-20") (:recorded (:rise-corrected s))))
      (is (= [6171 7161] (map :total [(:september-before s) (:september-after s)])))
      (is (= 7161 (:total (:september s)))))
    (testing "Basic from 10 September: Pro 9 days 6510 x 9/30 = 1953, Basic 21 days 3100 x 21/30 = 2170;
              4123, tax 195.3 -> 195 + 217 = 412, total 4535; 4535 - 7161 = -2626 (-2387, -239), carried by Pro"
      (is (= {:lines [{:plan :pro :days 9 :amount 1953} {:plan :basic :days 21 :amount 2170}]
              :subtotal 4123 :tax 412 :total 4535}
             (invoice (:downgrade s))))
      (is (= {:subtotal -2387 :tax -239 :total -2626 :action :carry-credit
              :credit-balance 0 :credit-applied 0 :due 0}
             (settled (:downgrade s)))))
    (testing "October, Basic 31 days 3410, less the 2626 credit: 784 due"
      (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge
              :credit-balance 2626 :credit-applied 2626 :due 784}
             (settled (:october s)))))
    (testing "cancelled on 14 October: October stays 3410 with nothing to settle"
      (is (= {:lines [{:plan :basic :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410}
             (invoice (:october-after-cancel s))))
      (is (= :none (:action (:october-after-cancel s)))))
    (testing "November, 30 days: 3100 + 310 = 3410 due as known on 13 October (credit 2626 - 2626 = 0);
              nothing as known on 14 October"
      (is (= {:total 3410 :action :charge :credit-balance 0 :due 3410}
             (select-keys (:november-before s) [:total :action :credit-balance :due])))
      (is (= {:lines [] :subtotal 0 :tax 0 :total 0} (invoice (:november-after s))))
      (is (= {:total 0 :action :none :due 0} (select-keys (:november-after s) [:total :action :due]))))
    (testing "September's credit reads back with its lines and reasons as issued on 13 September,
              after 7161 was issued: 4535 - 7161 = -2626"
      (let [{:keys [lines because] :as fact} (:explained s)]
        (is (= {:subtotal -2387 :tax -239 :total -2626 :settled-as :carry-credit :recorded (date "2026-09-13")
                :already-issued 7161}
               (select-keys fact [:subtotal :tax :total :settled-as :recorded :already-issued])))
        (is (= [{:plan :pro :days 9 :amount 1953} {:plan :basic :days 21 :amount 2170}]
               (mapv #(dissoc % :because) lines)))
        (is (= [[(date "2026-07-11") (date "2026-07-20") 6510 (date "2026-08-20")]
                [(date "2026-09-10") (date "2026-09-12") 3100 (date "2026-06-15")]]
               (for [{{:keys [plan-change price]} :because} lines]
                 [(:from plan-change) (:recorded plan-change) (:yen price) (:recorded price)])))
        (is (= [10 true :carry-credit]
               [(get-in because [:tax-rate :percent]) (get-in because [:rounding :default])
                (get-in because [:policy :on-overpayment])]))))
    (testing "credit entries: 2626 made in September, 2626 used in October"
      (is (= [[:made 2626] [:used 2626]] (map (juxt :kind :amount) (:credits s)))))))

(deftest the-demo-prints-its-story
  (let [out (with-out-str (demo/-main))
        lines (str/split-lines out)]
    (is (<= 60 (count lines) 100) (str (count lines) " lines"))
    (is (every? #(<= (count %) 80) lines) "fits an 80-column terminal")
    (doseq [landmark ["3. A backdated plan change"
                      "     total                 3,410                   5,720"
                      "     2,310 yen charged. The 3,410 issued first is not rewritten."
                      "     October's invoice 3,410; credit 2,626 applied; 784 due"
                      "     2026-10-14: no lines, nothing to charge, due 0"
                      "   Balance as known 2026-10-14: 0 yen"]]
      (is (some #{landmark} lines) landmark))))
