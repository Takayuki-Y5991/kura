(ns kura.adapter.simulated-payments
  "A payment port that moves no money: it answers as a script says, in memory, and keeps each
  key's first answer, as a real gateway keeps an idempotency key. The service's dev gateway, and
  the tests'. Forgets everything when the process stops."
  (:require [integrant.core :as ig]
            [kura.port :as port]))

;; state: an atom of {:answers {key answer} :charges [{:key :customer :yen}] :calls n}
(defrecord SimulatedPayments [script state]
  port/Payments
  (charge! [_ key customer-id yen]
    (let [{:keys [answers calls]} (swap! state update :calls (fnil inc 0))]
      (or (answers key)
          ;; :fail-before answers nothing and charges nothing; :fail-after charges and keeps the
          ;; answer, but the caller gets no answer, as on a timeout after the gateway acted
          (let [outcome (script {:key key :customer customer-id :yen yen :call calls})
                answer {:outcome (if (= :declined outcome) :declined :paid) :reference (str "sim_" calls)}]
            (when (= :fail-before outcome) (throw (ex-info "the payment gateway did not answer" {:key key})))
            (swap! state #(cond-> (assoc-in % [:answers key] answer)
                            (not= :declined outcome) (update :charges (fnil conj []) {:key key :customer customer-id :yen yen})))
            (when (= :fail-after outcome) (throw (ex-info "the payment gateway did not answer" {:key key})))
            answer)))))

(defn simulated
  "A simulated gateway. script, a function of {:key :customer :yen :call}, returns :paid,
  :declined, :fail-before or :fail-after for a key not seen before; by default everything is paid."
  ([] (simulated (constantly :paid)))
  ([script] (->SimulatedPayments script (atom {:answers {} :charges [] :calls 0}))))

(defn charges
  "What the gateway charged: [{:key :customer :yen}], in order."
  [payments]
  (:charges @(:state payments)))

(defmethod ig/init-key ::payments [_ _] (simulated))
