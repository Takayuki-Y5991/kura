(ns kura.token-hook
  "Dev tooling, not part of Kura: the token hook of the dev Ory Hydra in docker/hydra.yaml. Hydra
  posts each token request here before it signs the token; the hook answers with the tenant claim,
  read from the client's metadata, which only Hydra's admin API sets (`{\"tenant\": \"acme\"}`).
  Hydra's hook request carries the client id but not the metadata, so the hook asks the admin API
  for the client. Every request must carry the shared key in the header X-Hook-Key, which Hydra
  sends (`oauth2.token_hook.auth`). Without it, or with no tenant, or on any failure, Hydra issues
  no token: 403 is Hydra's access_denied, anything else not 200 its server_error. Started only by
  `clojure -M:serve`."
  (:require [cheshire.core :as json]
            [integrant.core :as ig])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.net Inet4Address InetSocketAddress NetworkInterface URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)
           (java.security MessageDigest)))

(defn- tenant-of-client
  "The tenant in the client's metadata, as Hydra's admin API gives it, or nil."
  [admin client-id]
  (let [response (.send (HttpClient/newHttpClient)
                        (.build (HttpRequest/newBuilder (URI. (str admin "/admin/clients/" (URLEncoder/encode ^String client-id "UTF-8")))))
                        (HttpResponse$BodyHandlers/ofString))]
    (when (= 200 (.statusCode response))
      (let [tenant (get-in (json/parse-string (.body response)) ["metadata" "tenant"])]
        (when (and (string? tenant) (seq tenant)) tenant)))))

(defn- respond [^HttpExchange exchange status ^String body]
  (let [bytes (.getBytes body "UTF-8")]
    (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
    (.sendResponseHeaders exchange status (if (empty? bytes) -1 (count bytes)))
    (with-open [out (.getResponseBody exchange)] (.write out bytes))))

(defn start
  "The hook's server on host:port (0 takes a free one). `key` is the shared key, a char array;
  `claim`, the claim's name; `admin`, Hydra's admin URL."
  ^HttpServer [{:keys [host port admin claim ^chars key]}]
  (let [expected (.getBytes (String. key) "UTF-8")]
    (doto (HttpServer/create (InetSocketAddress. ^String host (int port)) 0)
      (.createContext "/token-hook"
                      (reify HttpHandler
                        (handle [_ exchange]
                          (try
                            (let [sent (some-> (.getFirst (.getRequestHeaders exchange) "X-Hook-Key") (.getBytes "UTF-8"))]
                              ;; constant time, so the key cannot be guessed byte by byte
                              (if-not (and sent (MessageDigest/isEqual expected sent))
                                (respond exchange 401 "")
                                (let [client-id (get-in (json/parse-string (slurp (.getRequestBody exchange))) ["request" "client_id"])]
                                  (if-let [tenant (when (string? client-id) (tenant-of-client admin client-id))]
                                    (respond exchange 200 (json/generate-string {:session {:access_token {claim tenant}}}))
                                    (respond exchange 403 "")))))
                            (catch Exception _ (respond exchange 500 ""))))))
      (.start))))

(defn- docker-host-address
  "Where Hydra's container finds this host as host.docker.internal: on Linux, the address of the
  docker0 bridge (Docker's host-gateway); elsewhere, such as Docker Desktop, which forwards that
  name to the host's loopback, 127.0.0.1. Narrower than all interfaces either way."
  []
  (or (some->> (NetworkInterface/getByName "docker0") .getInetAddresses enumeration-seq
               (filter #(instance? Inet4Address %)) first .getHostAddress)
      "127.0.0.1"))

(defmethod ig/init-key ::server
  ;; :key-env names the environment variable of the shared key, read here and not with
  ;; #kura/secret-from-env, which would make every reader of the config file, tests too, need it
  [_ {:keys [key-env] :as opts}]
  (let [key (or (System/getenv key-env)
                (throw (ex-info (str "The environment variable " key-env " is not set; the dev token hook reads"
                                     " its shared key from it, as Hydra does (README, \"Try it\"; docs/walkthrough.md)")
                                {})))]
    ;; KURA_HOOK_HOST overrides the guess: Docker Desktop on a Linux host that also has docker0
    ;; forwards host.docker.internal to the host's loopback, not to the bridge
    (start (assoc opts :host (or (System/getenv "KURA_HOOK_HOST") (docker-host-address))
                  :key (.toCharArray ^String key)))))

(defmethod ig/halt-key! ::server [_ ^HttpServer server] (.stop server 0))
