(ns kura.dev-login
  "Dev tooling, not part of Kura: the login and consent app of the dev Ory Hydra in
  docker/hydra.yaml (`urls.login`, `urls.consent`), for the operator's page (/operator). Hydra has
  no sign-in screen of its own; it sends the browser here with a challenge, and this app accepts
  it at once through Hydra's admin API: no password, no screen. The subject is the client's id
  (`acme-operator`), and consent grants the scopes and audience the page asked for, which Hydra
  has already limited to the client's own (`ledger:read ledger:audit`, read only). Anyone who can
  reach 127.0.0.1 can sign in, so this is for a developer's machine only. Started only by
  `clojure -M:serve`."
  (:require [cheshire.core :as json]
            [integrant.core :as ig])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.net InetSocketAddress URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(defn- admin-call
  "Hydra's admin API: method on path with the challenge, and body as JSON for a PUT; the answer's
  JSON, or an exception naming the status."
  [admin method path challenge-name challenge body]
  (let [uri (URI. (str admin path "?" challenge-name "=" (URLEncoder/encode ^String challenge "UTF-8")))
        request (-> (HttpRequest/newBuilder uri)
                    (.header "Content-Type" "application/json")
                    (.method method (if body
                                      (HttpRequest$BodyPublishers/ofString (json/generate-string body))
                                      (HttpRequest$BodyPublishers/noBody)))
                    .build)
        response (.send (HttpClient/newHttpClient) request (HttpResponse$BodyHandlers/ofString))]
    (if (= 200 (.statusCode response))
      (json/parse-string (.body response))
      (throw (ex-info (str "Hydra's admin API answered " (.statusCode response) " to " method " " path) {})))))

(defn accept-login
  "Accepts the login request: the subject is the client's id. Where Hydra sends the browser next."
  [admin challenge]
  (let [request (admin-call admin "GET" "/admin/oauth2/auth/requests/login" "login_challenge" challenge nil)]
    (get (admin-call admin "PUT" "/admin/oauth2/auth/requests/login/accept" "login_challenge" challenge
                     {:subject (get-in request ["client" "client_id"])})
         "redirect_to")))

(defn accept-consent
  "Accepts the consent request with the scopes and audience requested. Where Hydra sends the
  browser next."
  [admin challenge]
  (let [request (admin-call admin "GET" "/admin/oauth2/auth/requests/consent" "consent_challenge" challenge nil)]
    (get (admin-call admin "PUT" "/admin/oauth2/auth/requests/consent/accept" "consent_challenge" challenge
                     {:grant_scope (get request "requested_scope")
                      :grant_access_token_audience (get request "requested_access_token_audience")})
         "redirect_to")))

(defn- challenge-in [^HttpExchange exchange name]
  (some->> (.getRawQuery (.getRequestURI exchange))
           (re-find (re-pattern (str "(?:^|&)" name "=([^&]+)")))
           second
           (#(java.net.URLDecoder/decode ^String % "UTF-8"))))

(defn- answer [^HttpExchange exchange status headers ^String body]
  (let [bytes (.getBytes body "UTF-8")]
    (doseq [[k v] headers] (.add (.getResponseHeaders exchange) k v))
    (.sendResponseHeaders exchange status (if (empty? bytes) -1 (count bytes)))
    (with-open [out (.getResponseBody exchange)] (.write out bytes))))

(defn- step
  "A handler that accepts the challenge named name with accept, and redirects the browser on."
  [admin name accept]
  (reify HttpHandler
    (handle [_ exchange]
      (try
        (if-let [challenge (challenge-in exchange name)]
          (answer exchange 302 {"Location" (accept admin challenge)} "")
          (answer exchange 400 {"Content-Type" "text/plain"} (str "no " name)))
        (catch Exception e (answer exchange 502 {"Content-Type" "text/plain"} (ex-message e)))))))

(defn start
  "The app on 127.0.0.1:port (0 takes a free one); `admin`, Hydra's admin URL."
  ^HttpServer [{:keys [port admin]}]
  (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 0)
    (.createContext "/login" (step admin "login_challenge" accept-login))
    (.createContext "/consent" (step admin "consent_challenge" accept-consent))
    (.start)))

(defmethod ig/init-key ::server [_ opts] (start opts))

(defmethod ig/halt-key! ::server [_ ^HttpServer server] (.stop server 0))
