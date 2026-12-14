(ns kura.browser.operator
  "The operator's page, served by Kura at /operator: a tenant's operator signs in with the issuer
  (an authorization code with PKCE, as client `<tenant>-operator`) and reads one customer's
  account: where it stands, a row a month of what was issued and collected, one month's invoice
  with its reasons, and the history. The customer and the month are in the URL
  (`#/<customer>/<month's first day>`), so a reload, the back button and a shared link keep them.
  Reading only: the page sends GETs to the API and nothing else. What it reads off the history
  is `kura.browser.account`'s, and the invoice is checked here by `kura.core.owed`, the source
  the server runs. Every value from the ledger reaches the page as text, never as HTML."
  (:require [clojure.string :as str]
            [kura.browser.account :as account]))

;; --- the page's settings, from the HTML Kura serves ---

(defn- meta-content [name] (some-> (.querySelector js/document (str "meta[name='" name "']")) (.getAttribute "content")))
(def ^:private issuer (meta-content "kura-issuer"))
(def ^:private audience (meta-content "kura-audience"))
(def ^:private redirect-uri (str (.-origin js/location) "/operator"))
(def ^:private scopes "ledger:read ledger:audit")

(defn- stored [k] (.getItem js/sessionStorage (str "kura." k)))
(defn- store! [k v] (if v (.setItem js/sessionStorage (str "kura." k) v) (.removeItem js/sessionStorage (str "kura." k))))

;; --- the DOM, built from data: [tag attrs & children], text as strings ---

(defn- el [x]
  (cond (nil? x) (.createTextNode js/document "")
        (vector? x) (let [[tag attrs & children] x
                          [attrs children] (if (map? attrs) [attrs children] [{} (cons attrs children)])
                          node (.createElement js/document (name tag))]
                      (doseq [[k v] attrs :when (some? v)]
                        (if (fn? v)
                          (.addEventListener node (subs (name k) 3) v)
                          (.setAttribute node (name k) (str v))))
                      (doseq [child children]
                        (if (seq? child) (doseq [c child] (.appendChild node (el c))) (.appendChild node (el child))))
                      node)
        :else (.createTextNode js/document (str x))))

(defn- show! [view] (.replaceChildren (.getElementById js/document "app") (el view)))

;; --- sign-in: an authorization code with PKCE ---

(declare render-sign-in)

(defn- base64url [bytes]
  (-> (js/btoa (apply str (map #(js/String.fromCharCode %) (array-seq bytes))))
      (str/replace "+" "-") (str/replace "/" "_") (str/replace "=" "")))

(defn- random-text []
  (let [bytes (js/Uint8Array. 32)]
    (.getRandomValues js/crypto bytes)
    (base64url bytes)))

(defn- sign-in! [tenant]
  (let [verifier (random-text) state (random-text)]
    (store! "verifier" verifier)
    (store! "state" state)
    (store! "tenant" tenant)
    ;; the customer and month asked for, kept across the issuer's round trip
    (store! "return" (.-hash js/location))
    (-> (.digest (.-subtle js/crypto) "SHA-256" (.encode (js/TextEncoder.) verifier))
        (.then (fn [digest]
                 (set! (.-href js/location)
                       (str issuer "oauth2/auth?"
                            (js/URLSearchParams. #js {"response_type" "code" "client_id" (str tenant "-operator")
                                                      "redirect_uri" redirect-uri "scope" scopes "audience" audience
                                                      "state" state "code_challenge" (base64url (js/Uint8Array. digest))
                                                      "code_challenge_method" "S256"}))))))))

(defn- sign-out!
  "Forgets the token and everything read: a new page, at no customer."
  []
  (doseq [k ["token" "verifier" "state" "return"]] (store! k nil))
  (.replaceState js/history nil "" "/operator")
  (.reload js/location))

(defn- render-sign-in [error]
  (show! [:section {:class "sign-in"}
          [:p {:class "eyebrow"} "Kura"]
          [:h1 "A customer's account"]
          [:p {:class "lede"} "Sign in as your tenant's operator. You can read here; writes stay on the API."]
          (when error [:p {:class "notice error" :role "alert"} error])
          [:form {:class "stack"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [tenant (str/trim (.-value (.getElementById js/document "tenant")))]
                                 (when (seq tenant) (sign-in! tenant))))}
           [:label {:for "tenant"} "Tenant"]
           [:input {:id "tenant" :name "tenant" :autocomplete "organization" :required true :placeholder "acme"
                    :value (or (stored "tenant") "")}]
           [:button {:type "submit" :class "primary"} "Sign in"]]]))

(defn- finish-sign-in!
  "Back from the issuer with ?code and ?state: the code for a token, then the page."
  [params then]
  (let [code (.get params "code") state (.get params "state")]
    (.replaceState js/history nil "" (str "/operator" (stored "return")))
    (store! "return" nil)
    (if (or (not= state (stored "state")) (nil? (stored "verifier")))
      (render-sign-in "The sign-in did not match the one this page started; sign in again.")
      (-> (js/fetch (str issuer "oauth2/token")
                    #js {"method" "POST"
                         "body" (js/URLSearchParams. #js {"grant_type" "authorization_code" "code" code
                                                          "redirect_uri" redirect-uri
                                                          "client_id" (str (stored "tenant") "-operator")
                                                          "code_verifier" (stored "verifier")})})
          (.then (fn [response] (.then (.json response) (fn [body] [(.-ok response) (js->clj body)]))))
          (.then (fn [[ok body]]
                   (store! "verifier" nil)
                   (store! "state" nil)
                   (if ok
                     (do (store! "token" (get body "access_token")) (then))
                     (render-sign-in (str "The issuer refused the sign-in: " (get body "error_description" (get body "error")))))))
          (.catch (fn [e] (render-sign-in (str "The issuer could not be reached: " e))))))))

;; --- the API, read only ---

(defn- api
  "GET path with the token: a promise of [status body], body keywordized."
  [path]
  (-> (js/fetch path #js {"headers" #js {"Authorization" (str "Bearer " (stored "token"))}})
      (.then (fn [response] (.then (.json response) (fn [body] [(.-status response) (js->clj body :keywordize-keys true)]))))))

(defn- today [] (subs (.toISOString (js/Date.)) 0 10))

;; --- words and figures as the page shows them ---

(defn- yen [n] (when (some? n) (str (when (neg? n) "−") "¥" (.toLocaleString (abs n) "ja-JP"))))

(defn- day
  "An ISO day as the page shows it, in English, read in UTC as the service's days are."
  [iso]
  (when iso
    (.toLocaleDateString (js/Date. (str iso "T00:00:00Z")) "en-US"
                         #js {"timeZone" "UTC" "year" "numeric" "month" "short" "day" "numeric"})))

(defn- span-of [{:keys [start end]}] (str (day start) " – " (day end)))

(defn- short-span
  "A month as the statement shows it: Sep 1 – Oct 1, 2026, or with both years when they differ."
  [{:keys [start end]}]
  (if (= (subs start 0 4) (subs end 0 4))
    (str (str/replace (day start) (str ", " (subs start 0 4)) "") " – " (day end))
    (str (day start) " – " (day end))))
(defn- words [k] (str/replace (name k) "-" " "))
(defn- title [k] (let [w (words k)] (str (str/upper-case (subs w 0 1)) (subs w 1))))

(def ^:private amounts #{:subtotal :tax :total :amount :credit-applied :yen})
(def ^:private days #{:from :to :until :start :end :recorded})

(defn- fields
  "An entry's other fields as text, amounts in yen and days as the page shows them."
  [entry skip]
  (str/join " · " (for [[k v] entry :when (and (some? v) (not (contains? skip k)))]
                    (str (words k) " " (cond (amounts k) (yen v)
                                             (days k) (day v)
                                             (coll? v) (fields v #{})
                                             :else (words (str v)))))))

(def ^:private actions
  {"charge" "To charge" "none" "Nothing to settle" "refund" "To refund" "carry-credit" "Kept as credit"})

;; --- the page's state: the customer read, its months, the invoices fetched ---

(defonce ^:private state (atom {}))

(defn- href [customer start] (str "#/" (js/encodeURIComponent customer) (when start (str "/" start))))

(defn- route
  "The customer and month the URL names: [customer start], start nil for the current month."
  []
  (when-let [[_ customer start] (re-matches #"#/([^/]+)(?:/(\d{4}-\d{2}-\d{2}))?" (.-hash js/location))]
    [(js/decodeURIComponent customer) start]))

(declare render! load!)

(defn- failed
  "A refusal or failure of the API as a message; signed out when the token is no longer good."
  [status body]
  (if (= 401 status)
    (do (store! "token" nil) (reset! state {}) (render-sign-in "Your sign-in has ended; sign in again.") nil)
    (str "The API answered " status ": " (:error body))))

(defn- fetch-month! [customer {:keys [start end]}]
  (swap! state assoc-in [:owed start] :reading)
  (-> (api (str "/customers/" (js/encodeURIComponent customer) "/owed?"
                (js/URLSearchParams. #js {"start" start "end" end "known-on" (today)})))
      (.then (fn [[status body]]
               (when (= customer (:customer @state))
                 (if (= 200 status)
                   (swap! state assoc-in [:owed start] body)
                   (when-let [message (failed status body)] (swap! state assoc-in [:owed start] {:error message})))
                 (render!))))))

(defn- load!
  "Reads the customer the URL names, when it is not the one read, then its month."
  []
  (let [[customer start] (route)]
    (cond
      (nil? customer) (do (reset! state {}) (render!))
      (not= customer (:customer @state))
      (do (reset! state {:customer customer :reading true})
          (render!)
          (-> (api (str "/customers/" (js/encodeURIComponent customer) "/history"))
              (.then (fn [[status body]]
                       (when (= customer (:customer @state))
                         (if (= 200 status)
                           (let [history (:history body) months (account/months history (today))]
                             (reset! state {:customer customer :history history :months months
                                            :rows (account/statement history (today)) :owed {}})
                             (if (seq months)
                               (load!)
                               (do (swap! state assoc :error (str "No customer " customer " is on record.")) (render!))))
                           (when-let [message (failed status body)]
                             (reset! state {:customer customer :error message})
                             (render!))))))))
      :else
      (let [{:keys [rows owed]} @state
            ;; the month of today, or else the newest row, such as a cancelled customer's last month
            start (or start (account/month-of (reverse rows) (today)) (:start (first rows)))
            month (some #(when (= start (:start %)) %) (:rows @state))]
        (swap! state assoc :selected start)
        (when (and month (nil? (get owed start))) (fetch-month! customer month))
        (render!)))))

;; --- the account ---

(defn- row [label value & [class]]
  [:div {:class (str "row " class)} [:span {:class "label"} label] [:span {:class "value"} value]])

(defn- status-chip [{:keys [status cancellation]}]
  (case status
    :active [:span {:class "chip good"} "Active"]
    :cancelling [:span {:class "chip warn"} (str "Cancels from " (day (:from cancellation)))]
    :cancelled [:span {:class "chip"} (str "Cancelled from " (day (:from cancellation)))]))

(def ^:private payment-words {:paid "Paid" :declined "Declined" :pending "Awaiting answer"})

(defn- payment-chip [{:keys [state attempts]}]
  (when state
    [:span {:class (str "chip " (case state :paid "good" :declined "bad" "warn"))}
     (str (get payment-words state (title state)) (when (> attempts 1) (str " · " attempts " tries")))]))

(defn- summary-view [customer history]
  (let [{:keys [plan since credit last-payment cancellation] :as summary} (account/summary history (today))]
    [:section {:class "account"}
     [:div {:class "who"}
      [:p {:class "eyebrow"} "Customer"]
      [:h1 {:class "id"} customer]
      (status-chip summary)]
     [:div {:class "tiles"}
      [:div {:class "tile"} [:p {:class "label"} "Plan today"] [:p {:class "figure"} (if plan (title plan) "—")]]
      [:div {:class "tile"} [:p {:class "label"} "Customer since"] [:p {:class "figure"} (day since)]]
      [:div {:class "tile"} [:p {:class "label"} "Credit balance"] [:p {:class "figure"} (yen credit)]]
      [:div {:class "tile"} [:p {:class "label"} "Last payment"]
       [:p {:class "figure"} (if last-payment
                               (str (get payment-words (:outcome last-payment) (title (:outcome last-payment))) ", " (day (:on last-payment)))
                               "None collected")]]
      (when cancellation
        [:div {:class "tile"} [:p {:class "label"} "Cancellation"]
         [:p {:class "figure"} (str (day (:from cancellation)) ", " (words (:reason cancellation)))]])]]))

(defn- statement-view [customer rows selected]
  [:section {:class "card"}
   [:table {:class "statement"}
    [:thead [:tr [:th "Month"] [:th {:class "num"} "Issued"] [:th {:class "num"} "Credit used"] [:th "Payment"]]]
    [:tbody
     (for [{:keys [start issued credit-applied settled-as issues payment] :as month} rows]
       [:tr {:class (when (= start selected) "selected") :aria-current (when (= start selected) "true")}
        [:td {:class "nowrap"} [:a {:href (href customer start)} (short-span month)]]
        [:td {:class "num"} (if issued
                              [:span (yen issued)
                               (when (or (> issues 1) (= "carry-credit" settled-as))
                                 [:span {:class "sub"} (str (when (> issues 1) (str issues " issues"))
                                                            (when (and (> issues 1) (= "carry-credit" settled-as)) ", ")
                                                            (when (= "carry-credit" settled-as) "last kept as credit"))])]
                              [:span {:class "muted"} "Not issued"])]
        [:td {:class "num"} (when (and credit-applied (pos? credit-applied)) (yen credit-applied))]
        [:td (or (payment-chip payment) [:span {:class "muted"} "—"])]])]]])

(defn- detail-view [month owed]
  [:section {:class "card month" :aria-live "polite"}
   [:h2 (span-of month)]
   (cond
     (or (nil? owed) (= :reading owed)) [:p {:class "muted"} "Reading…"]
     (:error owed) [:p {:class "notice error" :role "alert"} (:error owed)]
     :else
     (let [{:keys [invoice issued]} (:because owed)
           here (try (:total (account/invoice-here month invoice)) (catch :default e (str "refused: " (ex-message e))))
           agrees? (= here (:total invoice))]
       [:div
        [:div {:class "due"}
         [:span {:class "label"} "Due now"]
         [:span {:class "amount"} (yen (:due owed))]
         [:span {:class "chip"} (get actions (:action owed) (some-> (:action owed) title))]]
        [:div {:class "list"}
         (row "Invoice as known today" (yen (:total invoice)))
         (row "Already issued" (yen (reduce + (map :total issued))))
         (row "Left to settle" (yen (:total owed)))
         (row "Credit applied" (yen (:credit-applied owed)))]
        [:h3 "Lines"]
        [:div {:class "list"}
         (if (seq (:lines invoice))
           (for [{:keys [plan days amount because]} (:lines invoice)
                 :let [{:keys [price plan-change]} because]]
             [:div {:class "line"}
              (row [:span [:strong (title plan)] [:span {:class "muted"} (str " · " days " days")]] (yen amount))
              [:p {:class "detail"}
               (str (yen (:yen price)) " a month, " (or (:tax-treatment price) "exclusive") " of tax · on this plan from "
                    (day (:from plan-change)) ", recorded " (day (:recorded plan-change)) " by " (or (:recorded-by plan-change) "no one"))]])
           [:p {:class "detail empty"} "No line: nothing is billed for this month."])
         (row "Subtotal" (yen (:subtotal invoice)) "sum")
         (row "Tax" (yen (:tax invoice)) "sum")
         (row "Total" (yen (:total invoice)) "sum total")]
        [:h3 "Why"]
        [:div {:class "list"}
         (for [[k v] (:because invoice) :when v]
           [:div {:class "row stacked"}
            [:span {:class "label"} (title k)]
            [:span {:class "detail"} (if (:default v)
                                       (str (words (:mode v)) ", " (words (:tax-level v)) ": the default, none being recorded")
                                       (fields v #{}))]])]
        [:p {:class (str "check " (if agrees? "good" "bad"))
             :title "Worked out again in this browser from the reasons above, with the server's own code (kura.core.owed)"}
         (if agrees?
           "✓ Checked in this browser: the same total"
           (str "✕ This browser works out " (if (number? here) (yen here) here) ", not " (yen (:total invoice))))]]))])

(def ^:private kinds
  {:all ["All" (constantly true)]
   :billing ["Billing" #{"issued" "collection" "collected"}]
   :terms ["Plan and terms" (complement #{"issued" "collection" "collected"})]})

(defn- history-view [customer history months shown]
  [:section
   [:div {:class "section-head"}
    [:h2 "History"]
    [:div {:class "segmented" :role "group" :aria-label "Show"}
     (for [[k [label _]] kinds]
       [:button {:aria-pressed (str (= k shown)) :on-click #(do (swap! state assoc :shown k) (render!))} label])]]
   [:div {:class "card"}
    [:table {:class "history"}
     [:thead [:tr [:th "Recorded"] [:th "What"] [:th "Details"] [:th "By"] [:th "Month"]]]
     [:tbody
      (for [entry (reverse history)
            :when ((second (kinds shown)) (:fact entry))
            :let [start (or (:start entry) (account/month-of months (:from entry)))]]
        [:tr
         [:td {:class "nowrap"} (day (:recorded entry))]
         [:td {:class "nowrap"} [:strong (title (:fact entry))]]
         [:td {:class "detail"} (fields entry #{:recorded :recorded-by :fact})]
         [:td {:class "nowrap"} (or (:recorded-by entry) [:span {:class "muted"} "no one"])]
         [:td {:class "nowrap"} (when start [:a {:href (href customer start)} (day start)])]])]]]])

(defn- render-account [{:keys [customer reading error history months rows selected owed shown]}]
  (show! [:div
          [:header {:class "bar"}
           [:a {:href "#/" :class "home"} [:strong "Kura"] [:span {:class "muted"} (str "  " (stored "tenant"))]]
           [:button {:class "link" :on-click sign-out!} "Sign out"]]
          [:form {:class "search"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [id (str/trim (.-value (.getElementById js/document "customer")))]
                                 (when (seq id) (set! (.-hash js/location) (href id nil)))))}
           [:label {:for "customer" :class "hidden"} "Customer id"]
           [:input {:id "customer" :name "customer" :spellcheck "false" :required true :autocomplete "off"
                    :placeholder "Customer id, such as cus_01JF…" :value (or customer "")}]
           [:button {:type "submit" :class "primary"} "Open"]]
          (cond
            (nil? customer) [:p {:class "muted empty"} "Enter a customer's id to read its account. The id comes from your own system: Kura keeps no names."]
            reading [:p {:class "muted empty"} "Reading…"]
            error [:p {:class "notice error" :role "alert"} error]
            :else
            (let [month (some #(when (= selected (:start %)) %) rows)]
              [:div
               (summary-view customer history)
               [:div {:class "columns"}
                [:div
                 [:h2 "Statement"]
                 (statement-view customer rows selected)]
                [:div
                 [:h2 "Month"]
                 (if month (detail-view month (get owed selected)) [:p {:class "muted"} "No such month for this customer."])]]
               (history-view customer history months (or shown :all))]))]))

(defn- render! [] (when (stored "token") (render-account @state)))

(defn- start []
  (let [params (js/URLSearchParams. (.-search js/location))]
    (.addEventListener js/window "hashchange" load!)
    (cond (.has params "error") (do (.replaceState js/history nil "" "/operator")
                                    (render-sign-in (str "The issuer refused the sign-in: " (or (.get params "error_description") (.get params "error")))))
          (.has params "code") (finish-sign-in! params load!)
          (stored "token") (load!)
          :else (render-sign-in nil))))

(when (exists? js/document) (start))
