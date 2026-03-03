(ns httpcljent.http
  (:refer-clojure :exclude [get])
  (:require [clojure.string :as str]
            [clojure.core.async :as async]
            #?(:clj [clojure.data.json :as json]))
  #?(:clj (:import (java.net URI)
                   (java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
                   (java.time Duration)
                   (java.util.concurrent CompletableFuture TimeUnit)
                   (java.util.function BiConsumer))))

(def ^:private default-client
  (delay
    #?(:clj {:httpcljent/client? true
             :http-client (HttpClient/newHttpClient)
             :defaults {}}
       :cljs {:httpcljent/client? true
              :defaults {}})))

(defn- ->str [x]
  (cond
    (nil? x) ""
    (keyword? x) (name x)
    :else (str x)))

(defn- normalize-headers [headers]
  (into {}
        (for [[k v] (or headers {})]
          [(-> (->str k) (str/lower-case)) (->str v)])))

(defn- encode-query [query-params]
  (let [pairs (for [[k v] (or query-params {})
                    :let [k' (->str k)
                          vseq (if (sequential? v) v [v])]
                    vv vseq
                    :when (some? vv)]
                [k' (->str vv)])]
    (when (seq pairs)
      #?(:clj
         (->> pairs
              (map (fn [[k v]]
                     (str (java.net.URLEncoder/encode k "UTF-8")
                          "="
                          (java.net.URLEncoder/encode v "UTF-8"))))
              (str/join "&"))
         :cljs
         (let [usp (js/URLSearchParams.)]
           (doseq [[k v] pairs]
             (.append usp k v))
           (.toString usp))))))

(defn- add-query [url query-params]
  (if-let [q (encode-query query-params)]
    (if (str/includes? url "?")
      (str url "&" q)
      (str url "?" q))
    url))

(defn- normalize-method [m]
  (-> (or m :get) name str/upper-case))

(defn- ensure-timeout-ms [timeout-ms]
  (when timeout-ms
    (when-not (and (integer? timeout-ms) (pos? timeout-ms))
      (throw (ex-info ":timeout-ms must be a positive integer" {:timeout-ms timeout-ms})))
    timeout-ms))

(defn- normalize-as [as]
  (or as :string))

(defn- validate-request! [{:keys [url method as]}]
  (when-not (string? url)
    (throw (ex-info ":url must be a string" {:url url})))
  (when-not (keyword? (or method :get))
    (throw (ex-info ":method must be a keyword" {:method method})))
  (when-not (#{:string :bytes :none :json :stream} (normalize-as as))
    (throw (ex-info ":as must be one of :string, :bytes, :none, :json, :stream" {:as as}))))

(defn client
  "Creates a reusable client with optional default request options.

  Supported keys:
  - :headers map
  - :timeout-ms positive int
  - :throw? boolean
  - :as one of :string, :bytes, :none, :json, :stream
  - (CLJ only) :connect-timeout-ms positive int
  - (CLJ only) :follow-redirects one of :always, :normal, :never"
  ([] (client nil))
  ([{:keys [headers timeout-ms throw? as connect-timeout-ms follow-redirects]
     :as _opts}]
   (let [defaults (cond-> {}
                    headers (assoc :headers headers)
                    timeout-ms (assoc :timeout-ms timeout-ms)
                    (some? throw?) (assoc :throw? throw?)
                    as (assoc :as as))]
     #?(:clj
        (let [builder (HttpClient/newBuilder)
              builder (if connect-timeout-ms
                        (.connectTimeout builder (Duration/ofMillis (ensure-timeout-ms connect-timeout-ms)))
                        builder)
              builder (case follow-redirects
                        :always (.followRedirects builder HttpClient$Redirect/ALWAYS)
                        :normal (.followRedirects builder HttpClient$Redirect/NORMAL)
                        :never (.followRedirects builder HttpClient$Redirect/NEVER)
                        nil builder
                        (throw (ex-info ":follow-redirects must be one of :always, :normal, :never" {:follow-redirects follow-redirects})))
              http-client (.build builder)]
          {:httpcljent/client? true
           :http-client http-client
           :defaults defaults})
        :cljs
        {:httpcljent/client? true
         :defaults defaults}))))

(defn- merge-defaults [defaults req]
  (let [defaults (or defaults {})
        req (or req {})
        merged (merge defaults req)
        headers (merge (or (:headers defaults) {}) (or (:headers req) {}))]
    (cond-> merged
      (seq headers) (assoc :headers headers))))

(defn- ensure-header [headers k v]
  (let [k (-> (->str k) str/lower-case)
        headers (or headers {})]
    (if (contains? headers k)
      headers
      (assoc headers k (->str v)))))

(defn- form-encode [m]
  (or (encode-query m) ""))

#?(:clj
   (defn- multipart-bytes
     "Builds an in-memory multipart/form-data body.

     Parts are maps:
     - :name (required)
     - :content string|bytes (required)
     - :filename string (optional)
     - :content-type string (optional)"
     [parts]
     (when-not (sequential? parts)
       (throw (ex-info ":multipart must be a sequential collection of parts" {:multipart parts})))
     (let [boundary (str "------------------------" (java.util.UUID/randomUUID))
           dash-boundary (str "--" boundary)
           crlf "\r\n"
           bytes-out (java.io.ByteArrayOutputStream.)
           write-str! (fn [^String s]
                        (.write bytes-out (.getBytes s java.nio.charset.StandardCharsets/UTF_8)))
           write-bytes! (fn [^bytes b]
                          (.write bytes-out b 0 (alength b)))
           ->bytes (fn [x]
                     (cond
                       (nil? x) (byte-array 0)
                       (string? x) (.getBytes ^String x java.nio.charset.StandardCharsets/UTF_8)
                       (bytes? x) x
                       :else (throw (ex-info "Multipart part :content must be string or bytes" {:content-type (type x)}))))]
       (doseq [{:keys [name content filename content-type]
                :as part} parts]
         (when-not (some? name)
           (throw (ex-info "Multipart part missing :name" {:part part})))
         (when-not (some? content)
           (throw (ex-info "Multipart part missing :content" {:part part})))
         (write-str! dash-boundary)
         (write-str! crlf)
         (write-str! (str "Content-Disposition: form-data; name=\"" (->str name) "\""))
         (when filename
           (write-str! (str "; filename=\"" (->str filename) "\"")))
         (write-str! crlf)
         (when content-type
           (write-str! (str "Content-Type: " (->str content-type) crlf)))
         (write-str! crlf)
         (write-bytes! (->bytes content))
         (write-str! crlf))
       (write-str! dash-boundary)
       (write-str! "--")
       (write-str! crlf)
       {:body (.toByteArray bytes-out)
        :content-type (str "multipart/form-data; boundary=" boundary)})))

(defn- prepare-body+headers
  [{:keys [body json form-params multipart as]
    :as req}]
  (let [provided (->> [(when (contains? req :body) :body)
                       (when (contains? req :json) :json)
                       (when (contains? req :form-params) :form-params)
                       (when (contains? req :multipart) :multipart)]
                      (remove nil?))]
    (when (> (count provided) 1)
      (throw (ex-info "Only one of :body, :json, :form-params, :multipart may be provided" {:provided provided})))
    #?(:clj
       (cond
         (contains? req :json)
         (let [s (json/write-str json)
               hs (-> (normalize-headers (:headers req))
                      (ensure-header "content-type" "application/json; charset=utf-8")
                      (cond-> (= (normalize-as as) :json)
                        (ensure-header "accept" "application/json")))]
           (-> req
               (assoc :body s)
               (assoc :headers hs)))

         (contains? req :form-params)
         (let [s (form-encode form-params)
               hs (-> (normalize-headers (:headers req))
                      (ensure-header "content-type" "application/x-www-form-urlencoded; charset=utf-8"))]
           (-> req
               (assoc :body s)
               (assoc :headers hs)))

         (contains? req :multipart)
         (let [{:keys [body content-type]} (multipart-bytes multipart)
               hs (-> (normalize-headers (:headers req))
                      (ensure-header "content-type" content-type))]
           (-> req
               (assoc :body body)
               (assoc :headers hs)))

         :else
         (update req :headers normalize-headers))
       :cljs
       (cond
         (contains? req :json)
         (let [s (js/JSON.stringify (clj->js json))
               hs (-> (normalize-headers (:headers req))
                      (ensure-header "content-type" "application/json; charset=utf-8")
                      (cond-> (= (normalize-as as) :json)
                        (ensure-header "accept" "application/json")))]
           (-> req
               (assoc :body s)
               (assoc :headers hs)))

         (contains? req :form-params)
         (let [s (form-encode form-params)
               hs (-> (normalize-headers (:headers req))
                      (ensure-header "content-type" "application/x-www-form-urlencoded; charset=utf-8"))]
           (-> req
               (assoc :body s)
               (assoc :headers hs)))

         (contains? req :multipart)
         (let [fd (js/FormData.)]
           (doseq [{:keys [name content filename content-type]
                    :as part} multipart]
             (when-not (some? name)
               (throw (ex-info "Multipart part missing :name" {:part part})))
             (when-not (some? content)
               (throw (ex-info "Multipart part missing :content" {:part part})))
             (cond
               (and filename content-type)
               (.append fd (->str name) (js/Blob. #js [content] #js {:type (->str content-type)}) (->str filename))
               filename
               (.append fd (->str name) content (->str filename))
               :else
               (.append fd (->str name) content)))
           ;; Do not set Content-Type for multipart in browsers; fetch will add boundary.
           (-> req
               (assoc :body fd)
               (update :headers normalize-headers)))

         :else
         (update req :headers normalize-headers)))))

#?(:clj
   (defn- body-publisher [body]
     (cond
       (nil? body) (HttpRequest$BodyPublishers/noBody)
       (string? body) (HttpRequest$BodyPublishers/ofString body)
       (bytes? body) (HttpRequest$BodyPublishers/ofByteArray body)
       :else (throw (ex-info ":body must be string, bytes, or nil" {:body-type (type body)})))))

#?(:clj
   (defn- body-handler [as]
     (case (normalize-as as)
       :none (HttpResponse$BodyHandlers/discarding)
       :bytes (HttpResponse$BodyHandlers/ofByteArray)
       :stream (HttpResponse$BodyHandlers/ofInputStream)
       ;; :json parses after the response is received
       :json (HttpResponse$BodyHandlers/ofString)
       :string (HttpResponse$BodyHandlers/ofString))))

#?(:clj
   (defn- headers->map [^java.net.http.HttpHeaders hs]
     (into {}
           (for [[k vs] (.map hs)]
             [(str/lower-case k) (str/join "," vs)]))))

#?(:clj
   (defn request
     "Performs an HTTP request.

     Options:
     - :method keyword, default :get
     - :url string (required)
     - :headers map
     - :query-params map (values may be sequential)
     - :body nil|string|bytes
     - :timeout-ms positive int (applies to request + body)
     - :as one of :string, :bytes, :none, :json, :stream (default :string)
     - :json clj value to encode as JSON request body (mutually exclusive with :body)
     - :form-params map to encode as x-www-form-urlencoded (mutually exclusive with :body)
     - :multipart sequential parts to encode as multipart/form-data (mutually exclusive with :body)
     - :throw? boolean (default true)";
     ([req] (request @default-client req))
     ([{:keys [http-client defaults] :as _client}
       {:keys [json-key-fn]
        :as req}]
      (let [req (-> (merge-defaults defaults req)
                    (prepare-body+headers))
            _ (validate-request! req)
            timeout-ms (ensure-timeout-ms (:timeout-ms req))
            url (add-query (:url req) (:query-params req))
            method (normalize-method (:method req))
            headers (:headers req)
            as (normalize-as (:as req))
            throw? (if (contains? req :throw?) (:throw? req) true)
            builder (-> (HttpRequest/newBuilder (URI/create url))
                        (.method method (body-publisher (:body req))))
            builder (if timeout-ms
                      (.timeout builder (Duration/ofMillis timeout-ms))
                      builder)
            builder (reduce (fn [b [k v]] (.header b k v)) builder headers)
            http-req (.build builder)
            ^java.net.http.HttpResponse resp (.send ^HttpClient http-client http-req (body-handler as))
            status (.statusCode resp)
            body' (let [b (.body resp)]
                    (if (= as :json)
                      (json/read-str b :key-fn (or json-key-fn keyword))
                      b))
            resp-map {:status status
                      :headers (headers->map (.headers resp))
                      :body body'
                      :url url}]
        (if (and throw? (>= status 400))
          (throw (ex-info "HTTP request failed" resp-map))
          resp-map)))))

#?(:clj
   (defn request-async
     "Async request. Returns a core.async channel that yields exactly one value:
     - {:ok resp-map} on success
     - {:error ex} on failure (network error or HTTP status>=400 when :throw? true)"
     ([req] (request-async @default-client req))
     ([{:keys [http-client defaults] :as _client}
       {:keys [json-key-fn]
        :as req}]
      (let [ch (async/chan 1)
            req (-> (merge-defaults defaults req)
                    (prepare-body+headers))
            _ (validate-request! req)
            timeout-ms (ensure-timeout-ms (:timeout-ms req))
            url (add-query (:url req) (:query-params req))
            method (normalize-method (:method req))
            headers (:headers req)
            as (normalize-as (:as req))
            throw? (if (contains? req :throw?) (:throw? req) true)
            builder (-> (HttpRequest/newBuilder (URI/create url))
                        (.method method (body-publisher (:body req))))
            builder (if timeout-ms
                      (.timeout builder (Duration/ofMillis timeout-ms))
                      builder)
            builder (reduce (fn [b [k v]] (.header b k v)) builder headers)
            http-req (.build builder)
            ^CompletableFuture fut (.sendAsync ^HttpClient http-client http-req (body-handler as))]
        (.whenComplete fut
                       (reify BiConsumer
                         (accept [_ resp ex]
                           (try
                             (if ex
                               (async/put! ch {:error ex} (fn [_] (async/close! ch)))
                               (let [^java.net.http.HttpResponse resp resp
                                     status (.statusCode resp)
                                     body' (let [b (.body resp)]
                                             (if (= as :json)
                                               (json/read-str b :key-fn (or json-key-fn keyword))
                                               b))
                                     resp-map {:status status
                                               :headers (headers->map (.headers resp))
                                               :body body'
                                               :url url}
                                     result (if (and throw? (>= status 400))
                                              {:error (ex-info "HTTP request failed" resp-map)}
                                              {:ok resp-map})]
                                 (async/put! ch result (fn [_] (async/close! ch)))))
                             (catch Throwable t
                               (async/put! ch {:error t} (fn [_] (async/close! ch))))))))
        ch))))

#?(:cljs
   (defn- resp-headers->map [headers]
     (let [m (transient {})]
       (.forEach headers (fn [v k _] (assoc! m (str/lower-case k) v)))
       (persistent! m))))

#?(:cljs
   (defn request
     "CLJS implementation backed by fetch. Returns a js/Promise that resolves to {:status :headers :body :url}."
     ([req] (request @default-client req))
     ([{:keys [defaults] :as _client}
       {:keys []
        :as req}]
      (let [req (-> (merge-defaults defaults req)
                    (prepare-body+headers))
            _ (validate-request! req)
            timeout-ms (ensure-timeout-ms (:timeout-ms req))
            url (add-query (:url req) (:query-params req))
            method (normalize-method (:method req))
            headers (:headers req)
            as (normalize-as (:as req))
            throw? (if (contains? req :throw?) (:throw? req) true)
            controller (when timeout-ms (js/AbortController.))
            opts (cond-> {:method method
                          :headers (clj->js headers)}
                   (some? (:body req)) (assoc :body (:body req))
                   controller (assoc :signal (.-signal controller)))
            timeout-id (when timeout-ms
                         (js/setTimeout (fn [] (.abort controller)) timeout-ms))]
        (-> (js/fetch url (clj->js opts))
            (.then (fn [resp]
                     (let [status (.-status resp)
                           hs (resp-headers->map (.-headers resp))
                           p (case as
                               :none (js/Promise.resolve nil)
                               :bytes (.arrayBuffer resp)
                               :stream (js/Promise.resolve (.-body resp))
                               :json (.json resp)
                               :string (.text resp))]
                       (.then p (fn [body]
                                  (when timeout-id (js/clearTimeout timeout-id))
                                  (let [body' (if (= as :json)
                                                (js->clj body :keywordize-keys true)
                                                body)
                                        resp-map {:status status :headers hs :body body' :url url}]
                                    (if (and throw? (>= status 400))
                                      (throw (ex-info "HTTP request failed" resp-map))
                                      resp-map))))))))))))

#?(:cljs
   (defn request-async
     "CLJS async request wrapper. Returns a core.async channel that yields exactly one value:
     - {:ok resp-map} on success
     - {:error ex} on failure"
     ([req] (request-async @default-client req))
     ([client req]
      (let [ch (async/chan 1)]
        (-> (request client req)
            (.then (fn [resp]
                     (async/put! ch {:ok resp} (fn [_] (async/close! ch)))))
            (.catch (fn [e]
                      (async/put! ch {:error e} (fn [_] (async/close! ch))))))
        ch))))

(defn get
  ([url] (get url nil))
  ([a b]
   (if (and (map? a) (:httpcljent/client? a))
     (get a b nil)
     (request (merge {:method :get :url a} b))))
  ([client url opts]
   (request client (merge {:method :get :url url} opts))))

(defn post
  ([url] (post url nil))
  ([a b]
   (if (and (map? a) (:httpcljent/client? a))
     (post a b nil)
     (request (merge {:method :post :url a} b))))
  ([client url opts]
   (request client (merge {:method :post :url url} opts))))

(defn put
  ([url] (put url nil))
  ([a b]
   (if (and (map? a) (:httpcljent/client? a))
     (put a b nil)
     (request (merge {:method :put :url a} b))))
  ([client url opts]
   (request client (merge {:method :put :url url} opts))))

(defn delete
  ([url] (delete url nil))
  ([a b]
   (if (and (map? a) (:httpcljent/client? a))
     (delete a b nil)
     (request (merge {:method :delete :url a} b))))
  ([client url opts]
   (request client (merge {:method :delete :url url} opts))))
