(ns kura.browser.operator
  "The operator's page, served by Kura at /operator: a tenant's operator signs in with the issuer
  (an authorization code with PKCE, as client `<tenant>-operator`) and reads one customer's
  account: what it owes for a month and why, and its history. Reading only: the page sends GETs
  to the API and nothing else. The months are the customer's own, from `kura.core.calendar`, and
  the invoice is checked here by `kura.core.owed`, the source the server runs. Every value from
  the ledger reaches the page as text, never as HTML."
  (:require [clojure.string :as str]
            [kura.core.calendar :as calendar]
            [kura.core.owed :as owed]))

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
    (-> (.digest (.-subtle js/crypto) "SHA-256" (.encode (js/TextEncoder.) verifier))
        (.then (fn [digest]
                 (set! (.-href js/location)
                       (str issuer "oauth2/auth?"
                            (js/URLSearchParams. #js {"response_type" "code" "client_id" (str tenant "-operator")
                                                      "redirect_uri" redirect-uri "scope" scopes "audience" audience
                                                      "state" state "code_challenge" (base64url (js/Uint8Array. digest))
                                                      "code_challenge_method" "S256"}))))))))

(defn- sign-out! []
  (doseq [k ["token" "tenant" "verifier" "state"]] (store! k nil))
  (render-sign-in nil))

(defn- render-sign-in [error]
  (show! [:section
          [:h1 "A customer's account"]
          [:p "Sign in as your tenant's operator. You can read here; writes stay on the API."]
          (when error [:p {:class "error"} error])
          [:form {:on-submit (fn [e]
                               (.preventDefault e)
                               (let [tenant (str/trim (.-value (.getElementById js/document "tenant")))]
                                 (when (seq tenant) (sign-in! tenant))))}
           [:label {:for "tenant"} "Tenant"]
           [:input {:id "tenant" :name "tenant" :autocomplete "organization" :required true :value (or (stored "tenant") "")}]
           [:button {:type "submit"} "Sign in"]]]))

(defn- finish-sign-in!
  "Back from the issuer with ?code and ?state: the code for a token, then the page."
  [params then]
  (let [code (.get params "code") state (.get params "state")]
    (.replaceState js/history nil "" "/operator")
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

;; --- what the page reckons with the shared source ---

(defn months
  "The customer's months from its first day of service, by its anchor day (`calendar/anchor-of`,
  `calendar/month-end`), up to the one after today's: [{:start :end}]."
  [history today]
  ;; shortcut: the anchor from the plan changes on the history, not the anchor day the first issue
  ;; recorded, which differs only when a plan change earlier than every other came after it; the
  ;; API then refuses the month (400, naming the anchor), which the page shows
  (let [changes (for [{:keys [fact from]} history :when (#{"sign-up" "plan-change"} fact)] {:from from})]
    (when (seq changes)
      (let [anchor (calendar/anchor-of {:changes changes})
            starts (iterate #(calendar/month-end anchor %) (first (sort (map :from changes))))
            [past [next-month]] (split-with #(not (pos? (compare % today))) starts)]
        (mapv (fn [start] {:start start :end (calendar/month-end anchor start)}) (concat past [next-month]))))))

(defn- keywords [m ks] (reduce (fn [m k] (if (string? (get m k)) (update m k keyword) m)) m ks))

(defn invoice-here
  "The invoice for the period, reckoned here by `owed/invoice` from the reasons the server gave
  under :because: each line's plan change and price, and the tax rate, rounding, discount and
  cancellation it applied. JSON's strings are keywords again where the core compares keywords."
  [{:keys [start end]} {:keys [lines because]}]
  (let [{:keys [tax-rate rounding discount cancellation]} because]
    (owed/invoice {:start start :end end
                   :changes (map #(keywords (get-in % [:because :plan-change]) [:plan]) lines)
                   :prices (map #(keywords (get-in % [:because :price]) [:plan :tax-treatment]) lines)
                   :tax-rates (remove nil? [tax-rate])
                   ;; the default rounding, used when none is in force, has no :from and is the core's own
                   :roundings (if (:default rounding) [] [(keywords rounding [:mode :tax-level])])
                   :discounts (remove nil? [discount])
                   :cancellations (remove nil? [(some-> cancellation (keywords [:reason]))])})))

;; --- the account ---

(defn- yen [n] (when (some? n) (str "¥" (.toLocaleString n "ja-JP"))))

(defn- fields
  "An entry's other fields as text, for the history and the reasons."
  [entry skip]
  (str/join ", " (for [[k v] entry :when (not (contains? skip k))]
                   (str (name k) " " (if (coll? v) (js/JSON.stringify (clj->js v)) v)))))

(defn- owed-view [period {:keys [because] :as owed}]
  (let [{:keys [invoice issued]} because
        here (try (:total (invoice-here period invoice)) (catch :default e (str "refused: " (ex-message e))))]
    [:section {:class "owed"}
     [:table {:class "figures"}
      [:tbody
       [:tr [:th "Invoice as known today"] [:td (yen (:total invoice))]]
       [:tr [:th "Already issued for this month"] [:td (yen (reduce + (map :total issued)))]]
       [:tr [:th "Left to settle"] [:td (yen (:total owed))] [:td (:action owed)]]
       [:tr [:th "Credit applied"] [:td (yen (:credit-applied owed))]]
       [:tr {:class "due"} [:th "Due"] [:td (yen (:due owed))]]]]
     [:p {:class (if (= here (:total invoice)) "agrees" "differs")}
      (if (= here (:total invoice))
        (str "Checked in this browser: the invoice reckoned here from these reasons, with the server's own code, is "
             (yen here) " too.")
        (str "The invoice reckoned in this browser is " (if (number? here) (yen here) here)
             ", not the server's " (yen (:total invoice)) "."))]
     [:h3 "Lines"]
     [:table
      [:thead [:tr [:th "Plan"] [:th "Days"] [:th "Amount"] [:th "Price"] [:th "Plan from"] [:th "Recorded"]]]
      [:tbody
       (for [{:keys [plan days amount because]} (:lines invoice)
             :let [{:keys [price plan-change]} because]]
         [:tr [:td plan] [:td days] [:td (yen amount)]
          [:td (str (yen (:yen price)) " a month, " (or (:tax-treatment price) "exclusive") " of tax, from " (:from price))]
          [:td (:from plan-change)]
          [:td (str (:recorded plan-change) " by " (or (:recorded-by plan-change) "no one"))]])]]
     [:p (str "Subtotal " (yen (:subtotal invoice)) ", tax " (yen (:tax invoice)) ", total " (yen (:total invoice)) ".")]
     [:h3 "Why"]
     [:ul
      (for [[k v] (:because invoice) :when v]
        [:li [:strong (name k)] " " (fields v #{})])]]))

(defn- history-view [history]
  [:section
   [:h2 "History"]
   [:table
    [:thead [:tr [:th "Recorded"] [:th "By"] [:th "Fact"] [:th "Details"]]]
    [:tbody
     (for [entry history]
       [:tr [:td (:recorded entry)] [:td (or (:recorded-by entry) "no one")] [:td (:fact entry)]
        [:td (fields entry #{:recorded :recorded-by :fact})]])]]])

(declare render-account)

(defn- failed
  "A refusal or failure of the API as a message; signed out when the token is no longer good."
  [status body]
  (if (= 401 status)
    (do (store! "token" nil) (render-sign-in "Your sign-in has ended; sign in again.") nil)
    (str "The API answered " status ": " (:error body))))

(defn- render-month [customer history months i]
  (let [period (nth months i)
        frame (fn [content]
                (render-account customer
                                [:div
                                 [:nav {:class "months"}
                                  [:button {:on-click #(render-month customer history months (dec i)) :disabled (when (zero? i) true)} "‹ Previous"]
                                  [:h2 (str (:start period) " to " (:end period))]
                                  [:button {:on-click #(render-month customer history months (inc i))
                                            :disabled (when (= i (dec (count months))) true)} "Next ›"]]
                                 content
                                 (history-view history)]))]
    (frame [:p "Reading…"])
    (-> (api (str "/customers/" (js/encodeURIComponent customer) "/owed?"
                  (js/URLSearchParams. #js {"start" (:start period) "end" (:end period) "known-on" (today)})))
        (.then (fn [[status body]]
                 (if (= 200 status)
                   (frame (owed-view period body))
                   (some->> (failed status body) (vector :p {:class "error"}) frame)))))))

(defn- read-customer! [customer]
  (render-account customer [:p "Reading…"])
  (-> (api (str "/customers/" (js/encodeURIComponent customer) "/history"))
      (.then (fn [[status body]]
               (if (= 200 status)
                 (let [history (:history body)
                       months (months history (today))]
                   (if (seq months)
                     (render-month customer history months (max 0 (- (count months) 2)))
                     (render-account customer [:p {:class "error"} (str "No customer " customer " is on record.")])))
                 (some->> (failed status body) (vector :p {:class "error"}) (render-account customer)))))))

(defn- render-account [customer content]
  (show! [:div
          [:header
           [:span (str "Operator of " (stored "tenant"))]
           [:button {:on-click sign-out!} "Sign out"]]
          [:form {:class "customer"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [id (str/trim (.-value (.getElementById js/document "customer")))]
                                 (when (seq id) (read-customer! id))))}
           [:label {:for "customer"} "Customer id"]
           [:input {:id "customer" :name "customer" :size 34 :spellcheck "false" :required true :value (or customer "")}]
           [:button {:type "submit"} "Read"]]
          content]))

(defn- start []
  (let [params (js/URLSearchParams. (.-search js/location))]
    (cond (.has params "error") (do (.replaceState js/history nil "" "/operator")
                                    (render-sign-in (str "The issuer refused the sign-in: " (or (.get params "error_description") (.get params "error")))))
          (.has params "code") (finish-sign-in! params #(render-account nil nil))
          (stored "token") (render-account nil nil)
          :else (render-sign-in nil))))

(when (exists? js/document) (start))
